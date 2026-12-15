package com.strgmai.deck.exception;

import static java.util.Objects.requireNonNull;

/** The upstream server's stream of a chat completion broke off, or ended before the completion did (#116). */
public class UpstreamStreamFailedException extends RuntimeException {
    public UpstreamStreamFailedException(final String message) {
        super(message);
    }

    public UpstreamStreamFailedException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** Never null: every constructor takes a message, which the error event sent to DEALER carries. */
    @Override
    public String getMessage() {
        return requireNonNull(
                super.getMessage(),
                "a UpstreamStreamFailedException always has a message"
        );
    }
}
