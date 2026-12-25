package com.strgmai.dealer.client;

import java.time.Duration;
import java.time.Instant;

/**
 * A DECK server that a lease call couldn't reach. It holds when DEALER may next ask the server for a lease, and how
 * long DEALER waits after the last failed call. Each further failure doubles the wait, up to a maximum (#463).
 */
record LeaseOutage(Instant retryAt, Duration backoff) {
    /** How much each failed lease call multiplies the wait before the next one. */
    private static final int BACKOFF_GROWTH = 2;

    /** The outage that a server's first failed lease call starts. */
    static LeaseOutage first(final Instant now, final Duration firstBackoff) {
        return new LeaseOutage(now.plus(firstBackoff), firstBackoff);
    }

    /** The outage after one more failed lease call. The wait doubles, up to {@code maxBackoff}. */
    LeaseOutage next(final Instant now, final Duration maxBackoff) {
        final var grownBackoff = backoff.multipliedBy(BACKOFF_GROWTH);
        final var nextBackoff = grownBackoff.compareTo(maxBackoff) > 0 ? maxBackoff : grownBackoff;
        return new LeaseOutage(now.plus(nextBackoff), nextBackoff);
    }

    /** Whether DEALER still waits at {@code now}, so that no lease call goes to the server. */
    boolean waitsAt(final Instant now) {
        return now.isBefore(retryAt);
    }
}
