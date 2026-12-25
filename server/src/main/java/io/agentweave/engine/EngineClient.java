package io.agentweave.engine;

import java.util.function.Consumer;

public interface EngineClient {

    TaskResult execute(TaskRequest request, Consumer<EngineEvent> onProgress);

    /**
     * 尽力通知远程执行引擎中止指定版本的在途执行（离线回放模式下默认无操作）
     */
    default void cancel(String taskId, long leaseVersion) {}
}