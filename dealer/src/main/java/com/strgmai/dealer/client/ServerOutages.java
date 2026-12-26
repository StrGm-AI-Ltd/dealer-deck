package com.strgmai.dealer.client;

import static java.util.Objects.requireNonNull;

import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.types.ServerName;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The outages of the DECK servers, as DEALER sees them (D430). The call that starts an outage logs it, and the call
 * that ends it logs the end. A refresh and a lease call reach this class from two threads. So each method takes the
 * object's own lock, which guards {@link #outages} and {@link #refreshErrors}. A call still in flight when an outage
 * ends can start a new outage, and so log a second start.
 */
final class ServerOutages {
    private static final Logger log = LoggerFactory.getLogger(ServerOutages.class);

    private final Duration firstLeaseBackoff;
    private final Duration maxLeaseBackoff;
    private final Map<ServerName, ServerOutage> outages = new HashMap<>();
    /** The servers whose last refresh DECK answered with an error, so that a run of such answers is logged once. */
    private final Set<ServerName> refreshErrors = new HashSet<>();

    ServerOutages(final Duration firstLeaseBackoff, final Duration maxLeaseBackoff) {
        this.firstLeaseBackoff = firstLeaseBackoff;
        this.maxLeaseBackoff = maxLeaseBackoff;
    }

    /** Whether DEALER can connect to the server: the server has no outage. */
    synchronized boolean reachable(final ServerName serverName) {
        return !outages.containsKey(serverName);
    }

    /** When lease calls may go to the server again, if they still wait at {@code now}. */
    synchronized Optional<Instant> leaseCallsWaitUntil(
            final ServerName serverName,
            final Instant now
    ) {
        return Optional.ofNullable(outages.get(serverName))
                .flatMap(outage -> outage.leaseCallsWaitUntil(now));
    }

    /** A refresh got the server's profiles. It ends an outage that a refresh's answer ends. */
    synchronized void recordRefreshedProfiles(final ServerName serverName, final Instant now) {
        if (refreshErrors.remove(serverName)) {
            log.info("DECK server {} answers its profile refresh again", serverName);
        }
        endOutageIfARefreshAnswerEndsIt(serverName, now);
    }

    /**
     * DECK answered a refresh with an error, or with a list that DEALER can't read. That isn't an outage, and a run
     * of such answers is logged once. DECK did answer, so the answer ends an outage that a refresh's answer ends.
     */
    synchronized void recordRefreshError(
            final ServerName serverName,
            final RuntimeException failure,
            final Instant now
    ) {
        if (refreshErrors.add(serverName)) {
            log.warn(
                    "DECK server {} answered its profile refresh with an error, or with a list that DEALER can't read; "
                            + "keeping the profiles it last offered",
                    serverName,
                    failure
            );
        } else {
            log.debug(
                    "DECK server {} still answers its profile refresh with an error, or with a list that DEALER "
                            + "can't read: {}",
                    serverName,
                    failure.getMessage()
            );
        }
        endOutageIfARefreshAnswerEndsIt(serverName, now);
    }

    /** A refresh couldn't connect to the server. The first such failure starts an outage, and logs it. */
    synchronized void recordRefreshFailure(
            final ServerName serverName,
            final DeckConnectionException failure,
            final Instant now
    ) {
        final var outage = outages.get(serverName);
        if (outage == null) {
            outages.put(serverName, ServerOutage.startedByRefresh(now));
            log.warn(
                    "DECK server {} can't be reached; keeping the profiles it last offered",
                    serverName,
                    failure
            );
        } else {
            outages.put(serverName, outage.withFailedRefresh());
            log.debug(
                    "DECK server {} still can't be reached: {}",
                    serverName,
                    failure.getMessage()
            );
        }
    }

    /** DECK answered a lease call, with a lease or with an error. Any answer ends the outage. */
    synchronized void recordLeaseCallAnswer(final ServerName serverName, final Instant now) {
        final var outage = outages.get(serverName);
        if (outage != null) {
            endOutage(serverName, outage, now);
        }
    }

    /**
     * A lease call couldn't connect to the server. The first such failure starts an outage, and logs it. Each failure
     * starts the lease calls' wait, or doubles it.
     */
    synchronized void recordLeaseCallFailure(
            final ServerName serverName,
            final DeckConnectionException failure,
            final Instant now
    ) {
        final var outage = outages.get(serverName);
        final var nextOutage = outage == null
                ? ServerOutage.startedByLeaseCall(now, firstLeaseBackoff)
                : outage.withFailedLeaseCall(now, firstLeaseBackoff, maxLeaseBackoff);
        outages.put(serverName, nextOutage);
        final var backoffMillis = requireNonNull(
                nextOutage.leaseCallWait(),
                "a failed lease call starts the lease calls' wait"
        )
                .backoff()
                .toMillis();
        if (outage == null) {
            log.warn(
                    "DECK server {} can't be reached; DEALER asks it for a lease again in {} ms",
                    serverName,
                    backoffMillis,
                    failure
            );
        } else {
            log.debug(
                    "DECK server {} still can't be reached; DEALER asks it for a lease again in {} ms: {}",
                    serverName,
                    backoffMillis,
                    failure.getMessage()
            );
        }
    }

    private void endOutageIfARefreshAnswerEndsIt(final ServerName serverName, final Instant now) {
        final var outage = outages.get(serverName);
        if (outage != null && outage.endsAtRefreshAnswer(now)) {
            endOutage(serverName, outage, now);
        }
    }

    private void endOutage(
            final ServerName serverName,
            final ServerOutage outage,
            final Instant now
    ) {
        outages.remove(serverName);
        log.info(
                "DECK server {} is reachable again, after an outage of {} ms",
                serverName,
                Duration.between(outage.since(), now).toMillis()
        );
    }
}
