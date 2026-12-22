package com.strgmai.deck.exception;

/**
 * The upstream server couldn't be reached. The upstream server is the server behind DECK that answers a chat.
 * {@code timedOut} says whether the server timed out while connecting or waiting for the answer to start (a 504).
 * Otherwise, the connection failed: for example, it was refused or dropped (a 502).
 */
public class UpstreamUnreachableException extends RuntimeException {
    private final boolean timedOut;

    public UpstreamUnreachableException(
            final String message,
            final boolean timedOut
    ) {
        super(message);
        this.timedOut = timedOut;
    }

    /** {@code cause}: the client's failure that it translates. */
    public UpstreamUnreachableException(
            final String message,
            final boolean timedOut,
            final Throwable cause
    ) {
        super(message, cause);
        this.timedOut = timedOut;
    }

    public boolean timedOut() {
        return timedOut;
    }
}
