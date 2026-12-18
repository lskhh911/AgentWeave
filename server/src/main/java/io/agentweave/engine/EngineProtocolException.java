package io.agentweave.engine;

public class EngineProtocolException extends RuntimeException {
    public EngineProtocolException(String message) {
        super(message);
    }
    public EngineProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
