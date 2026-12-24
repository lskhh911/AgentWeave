package io.agentweave.engine;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public class ReplayEngineClient implements EngineClient {

    private final Path fixtureFile;
    private final Path benchmarkFixtureFile;
    private final ObjectMapper objectMapper;
    private final long stepDelayMs;


    public ReplayEngineClient(Path fixtureFile, ObjectMapper objectMapper) {
        this(fixtureFile, fixtureFile, objectMapper);
    }

    public ReplayEngineClient(Path chatFixtureFile, Path benchmarkFixtureFile, ObjectMapper objectMapper) {
        this(chatFixtureFile, benchmarkFixtureFile, objectMapper, 0L);
    }

    public ReplayEngineClient(Path chatFixtureFile, Path benchmarkFixtureFile, ObjectMapper objectMapper, long stepDelayMs) {
        this.fixtureFile = chatFixtureFile;
        this.benchmarkFixtureFile = benchmarkFixtureFile;
        this.objectMapper = objectMapper;
        this.stepDelayMs = Math.max(0L, stepDelayMs);
    }

    @Override
    public TaskResult execute(TaskRequest request, Consumer<EngineEvent> onProgress) {
        Path target = selectFixture(request);
        try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
            List<String> lines = reader.lines().filter(line -> !line.isBlank()).toList();
            return parseLines(lines, onProgress);
        } catch (IOException e) {
            throw new EngineProtocolException("读取回放文件失败: " + target, e);
        }
    }

    private Path selectFixture(TaskRequest request) {
        if (request == null) return fixtureFile;
        if ("BENCHMARK".equals(request.mode()) && Files.exists(benchmarkFixtureFile)) {
            return benchmarkFixtureFile;
        }
        // Chat 模式下如果用户在追问“加 8”，根据是否携带了历史上下文返回不同轨迹！
        if ("CHAT".equals(request.mode()) && request.question() != null
                && request.question().matches("(?s).*(?:加|[+＋])\\s*8(?![0-9]).*")) {
            Path dir = fixtureFile.getParent();
            if (dir != null) {
                boolean hasPriorContext = request.history() != null && !request.history().isEmpty();
                Path candidate = dir.resolve(hasPriorContext ? "sum-followup-58.ndjson" : "sum-clarify.ndjson");
                if (Files.exists(candidate)) {
                    return candidate;
                }
            }
        }
        return fixtureFile;
    }

    // 单独抽成包可见或 public 方法，方便单元测试直接喂字符串列表测故障！
    public TaskResult parseLines(List<String> lines, Consumer<EngineEvent> onProgress) {
        Map<Long, Map<String, Object>> seenBySeq = new HashMap<>();
        long expectedSeq = 1L;
        TaskResult finalResult = null;

        for (String line : lines) {
            if (line == null || line.isBlank()) continue;

            final Map<String, Object> rawMap;
            final EngineEvent parsed;
            try {
                rawMap = objectMapper.readValue(line, new TypeReference<>() {});
                parsed = objectMapper.convertValue(rawMap, EngineEvent.class);
            } catch (Exception e) {
                throw new EngineProtocolException("非法 NDJSON 行: " + line, e);
            }

            if (parsed.seq() <= 0 || parsed.type() == null || parsed.type().isBlank()) {
                throw new EngineProtocolException("事件缺少合法 seq 或 type: " + line);
            }

            // 铁律 1：检查序号去重与冲突
            if (seenBySeq.containsKey(parsed.seq())) {
                Map<String, Object> previous = seenBySeq.get(parsed.seq());
                if (previous.equals(rawMap)) {
                    continue; // 完全相同的重复行，幂等忽略
                }
                throw new EngineProtocolException("协议冲突：相同 seq=" + parsed.seq() + " 但内容不一致");
            }

            if (parsed.seq() != expectedSeq) {
                throw new EngineProtocolException("事件序号不连续：期望 " + expectedSeq + "，实际 " + parsed.seq());
            }
            seenBySeq.put(parsed.seq(), rawMap);
            expectedSeq++;

            // 铁律 2：终态唯一，且根据契约决定回调与结果封装
            EngineEvent event = new EngineEvent(
                    parsed.seq(), parsed.type(), parsed.round(), parsed.step(),
                    parsed.model(), parsed.tool(), parsed.output(), parsed.answer(),
                    parsed.reason(), parsed.failures(), parsed.evidenceRound(), rawMap
            );

            if (finalResult != null) {
                throw new EngineProtocolException("终态事件之后不允许再出现新事件，seq=" + event.seq());
            }

            if (event.isTerminal()) {
                finalResult = toTaskResult(event);
            } else {
                onProgress.accept(event);
                if (stepDelayMs > 0) {
                    try {
                        Thread.sleep(stepDelayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new EngineProtocolException("回放等待被中断", ie);
                    }
                }
            }
        }

        // 铁律 3：流关闭时必须已经收到合法终态
        if (finalResult == null) {
            throw new EngineProtocolException("执行流已结束但未收到终态事件（疑似引擎中断）");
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
