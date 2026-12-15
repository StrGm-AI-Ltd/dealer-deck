package com.strgmai.openai.client.exception;

/** An OpenAI-compatible server couldn't be reached: the connection was refused, failed or timed out. */
public class OpenAiUnreachableException extends RuntimeException {
    /** {@code cause}: the connection's failure. */
    public OpenAiUnreachableException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
