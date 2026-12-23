package io.agentweave.dispatch;

public record TaskDispatchMessage(
        int schemaVersion,
        long outboxId,
        String taskId,
        int dispatchNo,
        String mode
) {}