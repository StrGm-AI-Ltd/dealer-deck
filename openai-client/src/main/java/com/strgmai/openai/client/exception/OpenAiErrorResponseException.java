package com.strgmai.openai.client.exception;

import org.jspecify.annotations.Nullable;

/**
 * An OpenAI-compatible server answered a chat with an error status. {@code errorBody} is the error body, as the server
 * sent it. It's blank when the server sent none. {@code retryAfter} is the server's {@code Retry-After}, if any.
 */
public class OpenAiErrorResponseException extends RuntimeException {
    /** What the server's error status means. */
    public enum Reason {
        /** Too many requests: retry later. */
        RATE_LIMITED,
        /** The credential was rejected. */
        CREDENTIAL_REJECTED,
        /** The request itself was rejected, for example for an unknown model or invalid content. */
        REQUEST_REJECTED,
        /** Any other error. */
        UNAVAILABLE,
        /** The server answered with an error whose body couldn't be read. */
        UNREADABLE
    }

    private final Reason reason;
    private final String errorBody;
    private final @Nullable String retryAfter;

    /** {@code cause}: why the error body couldn't be read, for {@link Reason#UNREADABLE}. */
    public OpenAiErrorResponseException(
            final Reason reason,
            final String message,
            final String errorBody,
            final @Nullable String retryAfter,
            final @Nullable Throwable cause
    ) {
        super(message, cause);
        this.reason = reason;
        this.errorBody = errorBody;
        this.retryAfter = retryAfter;
    }

    public Reason reason() {
        return reason;
    }

    public String errorBody() {
        return errorBody;
    }

    public @Nullable String retryAfter() {
        return retryAfter;
    }
}
