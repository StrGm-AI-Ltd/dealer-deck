package com.strgmai.deck.controller;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/** A request that DECK rejects, which becomes an OpenAI-style response. */
public class ApiException extends RuntimeException {
    final HttpStatus status;
    final String type;

    public ApiException(final HttpStatus status, final String type, final String message) {
        this(status, type, message, null);
    }

    /** {@code cause}: the exception that showed that the request is at fault, for example the parser's. */
    public ApiException(
            final HttpStatus status,
            final String type,
            final String message,
            final @Nullable Throwable cause
    ) {
        super(message, cause);
        this.status = status;
        this.type = type;
    }
}
