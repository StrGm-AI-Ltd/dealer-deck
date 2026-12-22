package com.strgmai.openai.client.exception;

/**
 * An OpenAI-compatible server couldn't be reached: the connection was refused, failed or timed out. {@code timedOut}
 * says whether the connection timed out rather than failing. It can time out while connecting, or while waiting for the
 * answer to start.
 */
public class OpenAiUnreachableException extends RuntimeException {
    private final boolean timedOut;

    /** {@code cause}: the connection's failure. */
    public OpenAiUnreachableException(
            final String message,
            final boolean timedOut,
            final Throwable cause
    ) {
        super(message, cause);
        this.timedOut = timedOut;
    }

    public boolean timedOut() {
        return timedOut;
    }
}
