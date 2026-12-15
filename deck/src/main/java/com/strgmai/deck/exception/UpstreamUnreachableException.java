package com.strgmai.deck.exception;

/**
 * The upstream server, the server behind DECK that answers a chat, couldn't be reached. {@code timedOut} says whether it
 * timed out, connecting or waiting for the answer to start (a 504), rather than refusing or dropping the connection (a
 * 502).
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

    /** {@code cause}: the client's failure it translates. */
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
