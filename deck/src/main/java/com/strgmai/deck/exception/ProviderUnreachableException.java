package com.strgmai.deck.exception;

/** The provider behind a DECK server couldn't be reached. */
public class ProviderUnreachableException extends RuntimeException {
    public ProviderUnreachableException(final String message) {
        super(message);
    }

    /** {@code cause}: the client's failure it translates. */
    public ProviderUnreachableException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
