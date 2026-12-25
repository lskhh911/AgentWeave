package io.agentweave.engine;

import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HttpEngineClientTest {

    private HttpServer stubServer;
    private String baseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (stubServer != null) stubServer.stop(0);
    }

    @Test
    void shouldStreamNdjsonProgressivelyOverHttp() throws Exception {
        CountDownLatch firstEventArrived = new CountDownLatch(1);

        stubServer.createContext("/internal/v1/execute", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson; charset=utf-8");
            exchange.sendResponseHeaders(200, 0); // 0 = Chunked 流式传输
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("{\"seq\":1,\"type\":\"delegated\",\"round\":1,\"model\":\"deepseek-v3\",\"tool\":\"search\"}\n".getBytes(StandardCharsets.UTF_8));
                os.flush();

                // 关键验证：服务端还没发第 2 行、连接还没关时，Java 客户端必须已经实时收到第 1 行！
                boolean receivedLive = firstEventArrived.await(2, TimeUnit.SECONDS);
                assertTrue(receivedLive, "HttpEngineClient 必须实时逐行流式消费，不能等连接关闭才解析");

                os.write("{\"seq\":2,\"type\":\"completed\",\"round\":2,\"answer\":\"真流式返回成功\",\"evidenceRound\":1}\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        stubServer.start();

        HttpEngineClient client = new HttpEngineClient(baseUrl, objectMapper);
        List<EngineEvent> events = new ArrayList<>();

        TaskResult res = client.execute(sampleReq(), ev -> {
            events.add(ev);
            firstEventArrived.countDown();
        });

        assertEquals(1, events.size());
        assertEquals("deepseek-v3", events.getFirst().model());
        assertEquals(TaskResult.Outcome.COMPLETED, res.outcome());
        assertEquals("真流式返回成功", res.answer());
    }

    @Test
    void shouldFailWhenHttpStreamClosesWithoutTerminalEvent() {
        stubServer.createContext("/internal/v1/execute", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("{\"seq\":1,\"type\":\"delegated\",\"round\":1,\"model\":\"qwen\",\"tool\":\"python\"}\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                // 模拟 Python 进程崩溃：没发 completed 就直接关闭连接！
            }
        });
        stubServer.start();

        HttpEngineClient client = new HttpEngineClient(baseUrl, objectMapper);
        assertThrows(EngineProtocolException.class, () -> client.execute(sampleReq(), ev -> {}));
    }

    private TaskRequest sampleReq() {
        return new TaskRequest(1, "101", 1L, "CHAT", "你好",
                List.of(), List.of(), "default", "chat-v1", List.of(), 4, 8, 60);
    }
}