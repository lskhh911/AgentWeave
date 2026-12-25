package io.agentweave.engine;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

public class HttpEngineClient implements EngineClient {

    private static final Logger log = LoggerFactory.getLogger(HttpEngineClient.class);
    private static final int MAX_LINE_LENGTH = 256 * 1024; // 单行事件最大 256KB 防内存溢出

    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public HttpEngineClient(String baseUrl, ObjectMapper objectMapper) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public TaskResult execute(TaskRequest request, Consumer<EngineEvent> onProgress) {
        final String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(request);
        } catch (Exception e) {
            throw new IllegalArgumentException("序列化 TaskRequest 失败", e);
        }

        int hardTimeoutSec = Math.max(15, request.timeoutSec() + 15);
        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/internal/v1/execute"))
                .timeout(Duration.ofSeconds(hardTimeoutSec))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                .build();

        final HttpResponse<Stream<String>> response;
        try {
            response = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofLines());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cancel(request.taskId(), request.leaseVersion());
            throw new EngineProtocolException("调用 Python 引擎被中断", ie);
        } catch (Exception ex) {
            throw new EngineProtocolException("连接 Python 引擎失败 (" + baseUrl + "): " + ex.getMessage(), ex);
        }

        if (response.statusCode() != 200) {
            try (Stream<String> errLines = response.body()) {
                String preview = errLines.limit(5).reduce("", (a, b) -> a + " " + b).trim();
                throw new EngineProtocolException("Python 引擎返回异常状态码 " + response.statusCode() + ": " + preview);
            }
        }

        return consumeStream(request, response.body(), onProgress);
    }

    @Override
    public void cancel(String taskId, long leaseVersion) {
        try {
            URI uri = URI.create(baseUrl + "/internal/v1/executions/" + taskId + "/" + leaseVersion + "/cancel");
            HttpRequest cancelReq = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient.sendAsync(cancelReq, HttpResponse.BodyHandlers.discarding())
                    .exceptionally(ex -> {
                        log.debug("发送协作取消请求未送达(可忽略): uri={}, err={}", uri, ex.getMessage());
                        return null;
                    });
        } catch (Exception ignored) {}
    }

    private TaskResult consumeStream(TaskRequest req, Stream<String> bodyStream, Consumer<EngineEvent> onProgress) {
        Map<Long, Map<String, Object>> seenBySeq = new HashMap<>();
        long expectedSeq = 1L;
        TaskResult finalResult = null;

        try (Stream<String> lines = bodyStream) {
            Iterator<String> it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next();
                if (line == null || line.isBlank()) continue;
                if (line.length() > MAX_LINE_LENGTH) {
                    throw new EngineProtocolException("单行 NDJSON 事件超过大小上限: " + line.length());
                }

                final Map<String, Object> rawMap;
                final EngineEvent parsed;
                try {
                    rawMap = objectMapper.readValue(line, new TypeReference<>() {});
                    parsed = objectMapper.convertValue(rawMap, EngineEvent.class);
                } catch (Exception e) {
                    throw new EngineProtocolException("非法 NDJSON 行: " + line, e);
                }

                if (parsed.seq() <= 0 || parsed.type() == null || parsed.type().isBlank()) {
                    throw new EngineProtocolException("事件缺少合法 seq 或 type");
                }

                if (seenBySeq.containsKey(parsed.seq())) {
                    if (seenBySeq.get(parsed.seq()).equals(rawMap)) continue;
                    throw new EngineProtocolException("协议冲突：相同 seq=" + parsed.seq() + " 但内容不一致");
                }
                if (parsed.seq() != expectedSeq) {
                    throw new EngineProtocolException("事件序号不连续：期望 " + expectedSeq + "，实际 " + parsed.seq());
                }
                seenBySeq.put(parsed.seq(), rawMap);
                expectedSeq++;

                if (finalResult != null) {
                    throw new EngineProtocolException("终态事件后不允许继续输出事件，seq=" + parsed.seq());
                }

                EngineEvent event = new EngineEvent(
                        parsed.seq(), parsed.type(), parsed.round(), parsed.step(),
                        parsed.model(), parsed.tool(), parsed.output(), parsed.answer(),
                        parsed.reason(), parsed.failures(), parsed.evidenceRound(), rawMap
                );

                if (event.isTerminal()) {
                    finalResult = toTaskResult(event);
                } else {
                    try {
                        onProgress.accept(event);
                    } catch (RuntimeException callbackAbort) {
                        // 例如租约已丢失（LeaseLostException），通知 Python 协作停止后向上抛出
                        cancel(req.taskId(), req.leaseVersion());
                        throw callbackAbort;
                    }
                }
            }
        }

        if (finalResult == null) {
            throw new EngineProtocolException("HTTP NDJSON 流已关闭但未收到合法终态（疑似 Python 服务中断）");
        }
        return finalResult;
    }

    private TaskResult toTaskResult(EngineEvent event) {
        return switch (event.type()) {
            case "completed" -> new TaskResult(
                    TaskResult.Outcome.COMPLETED, event.answer(), null, event.evidenceRound(), event);
            case "abstained" -> new TaskResult(
                    TaskResult.Outcome.ABSTAINED, null, event.reason(), null, event);
            case "failed" -> new TaskResult(
                    TaskResult.Outcome.FAILED, null, event.reason(), null, event);
            default -> throw new EngineProtocolException("未知终态类型: " + event.type());
        };
    }
}