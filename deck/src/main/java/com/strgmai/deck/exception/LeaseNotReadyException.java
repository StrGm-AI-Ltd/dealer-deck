package com.strgmai.deck.exception;

import com.strgmai.types.LeaseId;
import java.time.Duration;

/**
 * A chat on a lease whose model instance didn't run within the server's load timeout. The failure is that DECK's own
 * wait expired, not that the upstream server refused anything. The caller may ask again after {@code retryAfter}. By
 * then the instance may run, or its start may have failed. A failed start ends the lease.
 */
public class LeaseNotReadyException extends RuntimeException {
    private final Duration retryAfter;

    public LeaseNotReadyException(
            final LeaseId leaseId,
            final Duration waited,
            final Duration retryAfter
    ) {
        super("Lease %s's instance didn't run within %s s".formatted(leaseId, waited.toSeconds()));
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
