package com.strgmai.dealer.client;

import static java.util.Optional.empty;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * An outage of one DECK server: a time when DEALER can't reach it (D430). It holds when the outage began, and
 * whether a refresh of the server's profiles failed during it. If a lease call failed during it, it also holds the
 * lease calls' wait.
 */
record ServerOutage(Instant since, boolean refreshFailed, @Nullable LeaseCallWait leaseCallWait) {
    /** The outage that a refresh which can't reach the server starts. */
    static ServerOutage startedByRefresh(final Instant now) {
        return new ServerOutage(now, true, null);
    }

    /** The outage that a lease call which can't reach the server starts. Lease calls then wait {@code firstBackoff}. */
    static ServerOutage startedByLeaseCall(final Instant now, final Duration firstBackoff) {
        return new ServerOutage(now, false, LeaseCallWait.first(now, firstBackoff));
    }

    /** The outage after one more refresh that can't reach the server. */
    ServerOutage withFailedRefresh() {
        return new ServerOutage(since, true, leaseCallWait);
    }

    /** The outage after one more lease call that can't reach the server. The lease calls' wait starts, or doubles. */
    ServerOutage withFailedLeaseCall(
            final Instant now,
            final Duration firstBackoff,
            final Duration maxBackoff
    ) {
        final var nextWait = leaseCallWait == null
                ? LeaseCallWait.first(now, firstBackoff)
                : leaseCallWait.next(now, maxBackoff);
        return new ServerOutage(since, refreshFailed, nextWait);
    }

    /** When lease calls may go to the server again, if they still wait at {@code now}. */
    Optional<Instant> leaseCallsWaitUntil(final Instant now) {
        return leaseCallWait != null && leaseCallWait.waitsAt(now)
                ? Optional.of(leaseCallWait.retryAt())
                : empty();
    }

    /**
     * Whether a refresh that the server answers at {@code now} ends the outage. It does if a refresh failed during the
     * outage, or once the lease calls' wait has run out. A wait that is still running doesn't end otherwise.
     */
    boolean endsAtRefreshAnswer(final Instant now) {
        return refreshFailed || leaseCallsWaitUntil(now).isEmpty();
    }
}
