package io.agentweave.engine;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record EngineEvent(
        long seq,
        String type,
        Integer round,
        Integer step,
        String model,
        String tool,
        String output,
        String answer,
        String reason,
        Integer failures,
        Integer evidenceRound,
        Map<String, Object> raw
) {
    public boolean isTerminal() {
        return "completed".equals(type) || "abstained".equals(type) || "failed".equals(type);
    }

    @Bean
    @ConditionalOnProperty(name = "agentweave.engine.mode", havingValue = "replay", matchIfMissing = true)
    public EngineClient replayEngineClient(
            @Value("${agentweave.engine.replay-fixture:../fixtures/sum-ok.ndjson}") String chatFixture,
            @Value("${agentweave.engine.replay-benchmark-fixture:../fixtures/sum-benchmark.ndjson}") String benchFixture,
            @Value("${agentweave.engine.replay-step-delay-ms:350}") long stepDelayMs
    ) {
        return new ReplayEngineClient(Path.of(chatFixture), Path.of(benchFixture), new ObjectMapper(), stepDelayMs);
    }
}
