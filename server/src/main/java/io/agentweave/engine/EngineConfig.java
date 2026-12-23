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
            @Value("${agentweave.engine.replay-fixture:../fixtures/sum-ok.ndjson}") String fixturePath
    ) {
        // 使用独立的 ObjectMapper 解析引擎 NDJSON 事件
        return new ReplayEngineClient(Path.of(fixturePath), new ObjectMapper());
    }
}