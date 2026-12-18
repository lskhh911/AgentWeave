package io.agentweave.engine;

public record TaskResult(
        Outcome outcome,
        String answer,
        String reason,
        Integer evidenceRound,
        EngineEvent terminalEvent
) {
    public enum Outcome {
        COMPLETED, ABSTAINED, FAILED
    }
}
