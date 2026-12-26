package com.strgmai.dealer.client;

import java.time.Duration;
import java.time.Instant;

/**
 * How long lease calls to a DECK server wait during its outage (D430). It holds when DEALER may next ask the server for
 * a lease, and how long DEALER waits after the last failed call. Each further failure doubles the wait, up to a
 * maximum.
 */
record LeaseCallWait(Instant retryAt, Duration backoff) {
    /** How much each failed lease call multiplies the wait before the next one. */
    private static final int BACKOFF_GROWTH = 2;

    /** The wait that a server's first failed lease call starts. */
    static LeaseCallWait first(final Instant now, final Duration firstBackoff) {
        return new LeaseCallWait(now.plus(firstBackoff), firstBackoff);
    }

    /** The wait after one more failed lease call: it doubles, up to {@code maxBackoff}. */
    LeaseCallWait next(final Instant now, final Duration maxBackoff) {
        final var grownBackoff = backoff.multipliedBy(BACKOFF_GROWTH);
        final var nextBackoff = grownBackoff.compareTo(maxBackoff) > 0 ? maxBackoff : grownBackoff;
        return new LeaseCallWait(now.plus(nextBackoff), nextBackoff);
    }

    /** Whether DEALER still waits at {@code now}, so that no lease call goes to the server. */
    boolean waitsAt(final Instant now) {
        return now.isBefore(retryAt);
    }
}
