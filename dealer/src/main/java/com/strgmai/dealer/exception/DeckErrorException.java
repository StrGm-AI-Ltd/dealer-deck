package com.strgmai.dealer.exception;

import org.jspecify.annotations.Nullable;

/**
 * A DECK server refused a chat request. The exception holds the server's status and error body, which DEALER passes on
 * unchanged.
 */
public class DeckErrorException extends RuntimeException {
    private final int deckErrorStatus;
    private final String deckErrorBody;

    public DeckErrorException(final int deckErrorStatus, final String deckErrorBody) {
        this(deckErrorStatus, deckErrorBody, null);
    }

    /** {@code cause}: the client's exception for DECK's answer. */
    public DeckErrorException(
            final int deckErrorStatus,
            final String deckErrorBody,
            final @Nullable Throwable cause
    ) {
        super("DECK error " + deckErrorStatus, cause);
        this.deckErrorStatus = deckErrorStatus;
        this.deckErrorBody = deckErrorBody;
    }

    public int deckErrorStatus() {
        return deckErrorStatus;
    }

    public String deckErrorBody() {
        return deckErrorBody;
    }
}
