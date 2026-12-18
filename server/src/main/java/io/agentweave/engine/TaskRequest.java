package io.agentweave.engine;

import java.util.List;

public record TaskRequest(
        int schemaVersion,
        String taskId,
        long leaseVersion,
        String mode,
        String question,
        List<MessageItem> history,
        List<String> attachments,
        String profileId,
        String strategyId,
        List<String> allowedTools,
        int maxRounds,
        int maxSteps,
        int timeoutSec
) {
    public record MessageItem(String role, String content) {
    }
}
