package com.strgmai.dealer.exception;

/** DECK's stream of a chat completion broke off, or ended before the completion did (#116). */
public class DeckStreamFailedException extends RuntimeException {
    public DeckStreamFailedException(final String message) {
        super(message);
    }

    public DeckStreamFailedException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
