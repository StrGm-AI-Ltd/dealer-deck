package com.strgmai.dealer.exception;

/** A DECK server couldn't be reached. */
public class DeckUnreachableException extends RuntimeException {
    public DeckUnreachableException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** DEALER didn't call the server, because the server's last failure is too recent (#463). */
    public DeckUnreachableException(final String message) {
        super(message);
    }
}
