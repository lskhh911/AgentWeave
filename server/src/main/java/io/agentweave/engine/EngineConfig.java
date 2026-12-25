package io.agentweave.engine;

import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

@Configuration
public class EngineConfig {

    @Bean
    @ConditionalOnProperty(name = "agentweave.engine.mode", havingValue = "replay", matchIfMissing = true)
    public EngineClient replayEngineClient(
            @Value("${agentweave.engine.replay-fixture:../fixtures/sum-ok.ndjson}") String chatFixture,
            @Value("${agentweave.engine.replay-benchmark-fixture:../fixtures/sum-benchmark.ndjson}") String benchFixture
    ) {
        return new ReplayEngineClient(Path.of(chatFixture), Path.of(benchFixture), new ObjectMapper());
    }

    @Bean
    @ConditionalOnProperty(name = "agentweave.engine.mode", havingValue = "http")
    public EngineClient httpEngineClient(
            @Value("${agentweave.engine.base-url:http://127.0.0.1:8001}") String baseUrl
    ) {
        return new HttpEngineClient(baseUrl, new ObjectMapper());
    }
}