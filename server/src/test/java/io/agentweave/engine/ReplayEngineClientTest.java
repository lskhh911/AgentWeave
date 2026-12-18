package io.agentweave.engine;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReplayEngineClientTest {
    private  final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldReplayNormalEventsAndReturnCompletedAnswer() {
        Path fixture = Path.of("..", "fixtures", "sum-ok.ndjson");
        ReplayEngineClient client = new ReplayEngineClient(fixture, objectMapper);

        List<EngineEvent> progressEvents = new ArrayList<>();
        TaskResult result = client.execute(sampleRequest(), progressEvents::add);

        // 前 4 条是中间进度事件，第 5 条是终态
        assertEquals(4, progressEvents.size());
        assertEquals("model_1", progressEvents.get(0).model());
        assertEquals("format_breaker", progressEvents.get(1).type());
        assertEquals("model_2", progressEvents.get(2).model());
        assertEquals("50", progressEvents.get(3).output());

        assertEquals(TaskResult.Outcome.COMPLETED, result.outcome());
        assertEquals("这三项合计 50。", result.answer());
        assertEquals(2, result.evidenceRound());
    }

    @Test
    void shouldDetectInterruptedStreamWhenTerminalEventMissing() {
        ReplayEngineClient client = new ReplayEngineClient(Path.of("unused"), objectMapper);
        List<String> truncatedLines = List.of(
                "{\"seq\":1,\"type\":\"delegated\",\"round\":1,\"model\":\"model_1\",\"tool\":\"sum\"}",
                "{\"seq\":2,\"type\":\"tool_finished\",\"round\":1,\"step\":1,\"output\":\"50\"}"
                // 故意缺少最后一行的 completed 终态
        );

        EngineProtocolException ex = assertThrows(
                EngineProtocolException.class,
                () -> client.parseLines(truncatedLines, e -> {})
        );
        assertTrue(ex.getMessage().contains("未收到终态"));
    }

    @Test
    void shouldRejectConflictingEventWithSameSeq() {
        ReplayEngineClient client = new ReplayEngineClient(Path.of("unused"), objectMapper);
        List<String> conflictingLines = List.of(
                "{\"seq\":1,\"type\":\"delegated\",\"round\":1,\"model\":\"model_1\",\"tool\":\"sum\"}",
                "{\"seq\":1,\"type\":\"delegated\",\"round\":1,\"model\":\"model_2\",\"tool\":\"sum\"}", // 同 seq=1 但模型不同！
                "{\"seq\":2,\"type\":\"completed\",\"round\":2,\"answer\":\"50\",\"evidenceRound\":1}"
        );

        EngineProtocolException ex = assertThrows(
                EngineProtocolException.class,
                () -> client.parseLines(conflictingLines, e -> {})
        );
        assertTrue(ex.getMessage().contains("协议冲突"));
    }

    private TaskRequest sampleRequest() {
        return new TaskRequest(
                1, "901", 1L, "CHAT", "计算 12、18、20 的总和",
                List.of(), List.of(), "demo-v1", "chat-v1",
                List.of("sum"), 4, 8, 120
        );
    }
}
