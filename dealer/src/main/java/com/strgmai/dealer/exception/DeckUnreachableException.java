package com.strgmai.dealer.exception;

/** A DECK server couldn't be reached. */
public class DeckUnreachableException extends RuntimeException {
    public DeckUnreachableException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
