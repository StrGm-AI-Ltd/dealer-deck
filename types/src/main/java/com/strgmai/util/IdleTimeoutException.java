package com.strgmai.util;

import java.io.IOException;
import java.time.Duration;

/** A stream sent no data for its idle timeout, so it was closed. */
public class IdleTimeoutException extends IOException {
    private final Duration idleTimeout;

    public IdleTimeoutException(final Duration idleTimeout) {
        super("No data for " + idleTimeout.toSeconds() + " s");
        this.idleTimeout = idleTimeout;
    }

    public Duration idleTimeout() {
        return idleTimeout;
    }
}
