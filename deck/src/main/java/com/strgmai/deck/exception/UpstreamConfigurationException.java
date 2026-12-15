package com.strgmai.deck.exception;

/**
 * DECK's own configuration for a server behind it is wrong, so a chat can't reach it: on the LOCAL server, a board's
 * inference server rejected the key DECK sent, or the key file can't be read. The operator fixes the deployment; the
 * caller gets a 502, since nothing it sent was wrong.
 */
public class UpstreamConfigurationException extends RuntimeException {
    public UpstreamConfigurationException(final String message) {
        super(message);
    }

    /** {@code cause}: the failure it translates. */
    public UpstreamConfigurationException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
