package com.strgmai.deck.exception;

/**
 * DECK's own configuration for a server behind it is wrong, so a chat can't reach that server. On the LOCAL server, a
 * board's inference server rejected the key that DECK sent, or the key file can't be read. The operator fixes the
 * deployment. The caller gets a 502, since nothing that the caller sent was wrong.
 */
public class UpstreamConfigurationException extends RuntimeException {
    public UpstreamConfigurationException(final String message) {
        super(message);
    }

    /** {@code cause}: the failure that it translates. */
    public UpstreamConfigurationException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
