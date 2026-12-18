package io.agentweave.engine;

import java.util.function.Consumer;

public interface EngineClient {
    // OnProgress 通过回调函数将 EngineEvent 传递给调用者，以便在任务执行过程中提供实时反馈。
    TaskResult execute(TaskRequest request, Consumer<EngineEvent> onProgress);
}
