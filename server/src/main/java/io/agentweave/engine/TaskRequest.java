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
        int timeoutSec,
        RuntimeConfigPayload runtimeConfig
) {
    public TaskRequest(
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
        this(schemaVersion, taskId, leaseVersion, mode, question, history, attachments,
                profileId, strategyId, allowedTools, maxRounds, maxSteps, timeoutSec, null);
    }

    public record MessageItem(String role, String content) {}

    public record ModelSpecPayload(
            String providerName,
            String modelId,
            String baseUrl,
            String apiKey,
            boolean supportsVision,
            double inputPrice,
            double outputPrice
    ) {}

    public record ToolConfigPayload(
            String serperApiKey,
            String jinaApiKey,
            String httpProxy
    ) {}

    public record RuntimeConfigPayload(
            String executionStyle,
            boolean modelSwitched,
            ModelSpecPayload mainModel,
            List<ModelSpecPayload> subModels,
            ModelSpecPayload visionModel,
            ToolConfigPayload tools
    ) {
        public RuntimeConfigPayload(
                String executionStyle,
                ModelSpecPayload mainModel,
                List<ModelSpecPayload> subModels,
                ModelSpecPayload visionModel,
                ToolConfigPayload tools
        ) {
            this(executionStyle, false, mainModel, subModels, visionModel, tools);
        }

        public RuntimeConfigPayload withModelSwitched(boolean switched) {
            return new RuntimeConfigPayload(executionStyle, switched, mainModel, subModels, visionModel, tools);
        }
    }
}
