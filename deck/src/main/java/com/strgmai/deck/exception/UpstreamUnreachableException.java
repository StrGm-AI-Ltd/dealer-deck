package com.strgmai.deck.exception;

/** The upstream server, the server behind DECK that answers a chat, couldn't be reached. */
public class UpstreamUnreachableException extends RuntimeException {
    public UpstreamUnreachableException(final String message) {
        super(message);
    }

    /** {@code cause}: the client's failure it translates. */
    public UpstreamUnreachableException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
