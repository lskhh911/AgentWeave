package io.agentweave.engine;

import java.util.Map;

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
}
