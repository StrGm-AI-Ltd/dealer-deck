package com.strgmai.dealer.controller;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {
    final HttpStatus status;
    final String type;
    final @Nullable String param;

    public ApiException(final HttpStatus status, final String type, final String message) {
        this(status, type, message, null);
    }

    /** {@code param}: the request field or header at fault. */
    public ApiException(
            final HttpStatus status,
            final String type,
            final String message,
            final @Nullable String param
    ) {
        this(status, type, message, param, null);
    }

    /** {@code cause}: the exception that showed that the request is at fault, for example the parser's exception. */
    public ApiException(
            final HttpStatus status,
            final String type,
            final String message,
            final @Nullable String param,
            final @Nullable Throwable cause
    ) {
        super(message, cause);
        this.status = status;
        this.type = type;
        this.param = param;
    }
}
