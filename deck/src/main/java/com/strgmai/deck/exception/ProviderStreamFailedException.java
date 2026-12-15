package com.strgmai.deck.exception;

import static java.util.Objects.requireNonNull;

/** The provider's stream of a chat completion broke off, or ended before the completion did (#116). */
public class ProviderStreamFailedException extends RuntimeException {
    public ProviderStreamFailedException(final String message) {
        super(message);
    }

    public ProviderStreamFailedException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** Never null: every constructor takes a message, which the error event sent to DEALER carries. */
    @Override
    public String getMessage() {
        return requireNonNull(
                super.getMessage(),
                "a ProviderStreamFailedException always has a message"
        );
    }
}
