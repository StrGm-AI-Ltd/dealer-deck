package com.strgmai.dealer.client;

import static com.strgmai.util.Nulls.mapNullable;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.deck.client.DeckChatStream;
import com.strgmai.deck.client.DeckClient;
import com.strgmai.deck.client.config.DeckEndpoint;
import com.strgmai.deck.client.config.DeckTimeouts;
import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.exception.DeckLeaseConflictException;
import com.strgmai.deck.client.exception.DeckLeaseGoneException;
import com.strgmai.deck.client.exception.DeckResponseException;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.deck.client.model.DeckProfile;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The configured DECK servers, each called through its own {@link DeckClient}, which returns {@link DeckProfile}s and
 * {@link DeckLease}s. The client's exceptions stay here: the rest of DEALER sees DEALER's own.
 */
@Component
public class DeckRegistry {
    private static final Logger log = LoggerFactory.getLogger(DeckRegistry.class);

    private final Map<ServerName, DeckServerRef> servers = new LinkedHashMap<>();
    private final Map<ServerName, DeckClient> deckClients = new HashMap<>();
    /**
     * Guards each change of {@link #reachable} and {@link #leaseOutages}. A refresh and a lease call run on two
     * threads. Each decides from both maps whether it's the first to see an outage, so the outage is logged once.
     */
    private final Object reachabilityLock = new Object();
    /** Whether each server answered its last refresh. */
    private final Map<ServerName, Boolean> reachable = new ConcurrentHashMap<>();
    /** The servers that a lease call couldn't reach, and when DEALER may ask each one for a lease again (#463). */
    private final Map<ServerName, LeaseOutage> leaseOutages = new ConcurrentHashMap<>();
    private final Duration firstLeaseBackoff;
    private final Duration maxLeaseBackoff;
    private volatile List<ModelProfileRef> profiles = List.of();
    /**
     * The releases and evictions that DECK hasn't confirmed. DECK never expires a lease, so each one is retried until
     * DECK confirms it, or answers that the lease is already gone.
     */
    private final Set<LeaseEnd> unconfirmedLeaseEnds = ConcurrentHashMap.newKeySet();

    public DeckRegistry(final DealerProperties properties, final ObjectMapper mapper) {
        final var timeouts = new DeckTimeouts(
                Duration.ofSeconds(properties.timeouts().deckConnectSeconds()),
                Duration.ofSeconds(properties.timeouts().deckReadSeconds()),
                Duration.ofSeconds(properties.timeouts().chatConnectSeconds()),
                Duration.ofSeconds(properties.timeouts().chatIdleSeconds()),
                Duration.ofMinutes(properties.timeouts().chatMaxMinutes())
        );
        firstLeaseBackoff = Duration.ofMillis(properties.timers().unreachableBackoffMillis());
        maxLeaseBackoff = Duration.ofMillis(properties.timers().unreachableBackoffMaxMillis());
        if (properties.servers().isEmpty()) {
            log.warn("DEALER has no DECK servers (dealer.servers), so it offers no models");
        }
        properties.servers().forEach(serverConfig -> {
            final var credential = mapNullable(
                    serverConfig.providerCredentialEnv(),
                    System::getenv
            );
            servers.put(serverConfig.name(), new DeckServerRef(serverConfig));
            deckClients.put(
                    serverConfig.name(),
                    new DeckClient(
                            new DeckEndpoint(
                                    serverConfig.url(),
                                    serverConfig.key(),
                                    credential == null || credential.isBlank() ? null : credential
                            ),
                            timeouts,
                            mapper
                    )
            );
        });
        refreshProfiles();
    }

    private DeckClient clientOf(final DeckServerRef serverRef) {
        return requireNonNull(
                deckClients.get(serverRef.name()),
                "every configured DECK server has a client"
        );
    }

    @Scheduled(fixedDelayString = "${dealer.timers.deck-refresh-millis}")
    public void refreshProfiles() {
        final List<ModelProfileRef> next = new ArrayList<>();
        servers.values().forEach(serverRef -> {
            try {
                clientOf(serverRef)
                        .modelProfiles()
                        .forEach(profile -> next.add(new ModelProfileRef(serverRef, profile)));
                refreshAnswered(serverRef);
            } catch (RuntimeException exception) {
                // a failure of one server must not stop the other servers from being refreshed
                refreshFailed(serverRef, exception);
                profiles.stream()
                        .filter(profileRef -> profileRef.serverRef() == serverRef)
                        .forEach(next::add);
            }
        });
        profiles = List.copyOf(next);
    }

    /**
     * The server answered a refresh. If the last refresh had failed, the server's outage is over. Its lease calls then
     * stop waiting too, and the outage's end is logged.
     */
    private void refreshAnswered(final DeckServerRef serverRef) {
        synchronized (reachabilityLock) {
            if (Boolean.FALSE.equals(reachable.put(serverRef.name(), true))) {
                leaseOutages.remove(serverRef.name());
                log.info("DECK server {} is reachable again", serverRef.name());
            }
        }
    }

    /** A refresh failed. The outage is logged once, unless a lease call has logged it already. */
    private void refreshFailed(final DeckServerRef serverRef, final RuntimeException failure) {
        synchronized (reachabilityLock) {
            final var answeredBefore = !Boolean.FALSE.equals(
                    reachable.put(serverRef.name(), false)
            );
            if (answeredBefore && !leaseOutages.containsKey(serverRef.name())) {
                log.warn(
                        "DECK server {} can't be reached; keeping the profiles it last offered",
                        serverRef.name(),
                        failure
                );
            }
        }
    }

    public List<ModelProfileRef> profiles() {
        return profiles;
    }

    public Map<ServerName, DeckServerRef> servers() {
        return servers;
    }

    public boolean reachable(final ServerName serverName) {
        return reachable.getOrDefault(serverName, false);
    }

    /**
     * Acquires a lease on the profile's server. When the server holds the capacity for other leases, throws
     * {@link LeaseBlockedException}. When the server can't be reached, throws {@link DeckUnreachableException}, and
     * DEALER waits before it asks that server for a lease again. Until the wait ends, or a refresh sees the server
     * answer again, this method throws {@link DeckUnreachableException} without calling the server (#463).
     */
    public DeckLease acquireLease(
            final ModelProfileRef profileRef,
            final SessionRef sessionRef
    ) throws LeaseBlockedException {
        final var serverRef = profileRef.serverRef();
        final var leaseOutage = leaseOutages.get(serverRef.name());
        if (leaseOutage != null && leaseOutage.waitsAt(now())) {
            throw new DeckUnreachableException(
                    "DECK server %s unreachable; DEALER asks it for a lease again at %s"
                            .formatted(serverRef.name(), leaseOutage.retryAt())
            );
        }
        try {
            final var lease = clientOf(serverRef).acquireLease(
                    profileRef.profile().id(),
                    sessionRef
            );
            leaseCallAnswered(serverRef);
            return lease;
        } catch (DeckLeaseConflictException exception) {
            leaseCallAnswered(serverRef);
            throw new LeaseBlockedException(exception.blockers());
        } catch (DeckConnectionException exception) {
            leaseCallUnreachable(serverRef, exception);
            throw new DeckUnreachableException(
                    "DECK server " + serverRef.name() + " unreachable",
                    exception
            );
        }
    }

    /**
     * The server answered a lease call, so its lease outage is over. The end is logged here only if the refresh
     * didn't see the outage. Otherwise, the refresh logs the end when the server answers it.
     */
    private void leaseCallAnswered(final DeckServerRef serverRef) {
        synchronized (reachabilityLock) {
            if (leaseOutages.remove(serverRef.name()) != null && reachable(serverRef.name())) {
                log.info("DECK server {} is reachable again", serverRef.name());
            }
        }
    }

    /**
     * A lease call couldn't reach the server. The first failure starts a lease outage, and each further failure doubles
     * the wait before the next lease call. The outage is logged once, unless the refresh has logged it already.
     */
    private void leaseCallUnreachable(
            final DeckServerRef serverRef,
            final DeckConnectionException failure
    ) {
        synchronized (reachabilityLock) {
            final var previous = leaseOutages.get(serverRef.name());
            final var leaseOutage = previous == null
                    ? LeaseOutage.first(now(), firstLeaseBackoff)
                    : previous.next(now(), maxLeaseBackoff);
            leaseOutages.put(serverRef.name(), leaseOutage);
            if (previous == null && reachable(serverRef.name())) {
                log.warn(
                        "DECK server {} can't be reached; DEALER asks it for a lease again in {} ms",
                        serverRef.name(),
                        leaseOutage.backoff().toMillis(),
                        failure
                );
            } else {
                log.debug(
                        "DECK server {} still can't be reached; DEALER asks it for a lease again in {} ms: {}",
                        serverRef.name(),
                        leaseOutage.backoff().toMillis(),
                        failure.getMessage()
                );
            }
        }
    }

    /**
     * A lease, as its server reports it. When the server doesn't know the lease, throws {@link LeaseLostException}.
     * When the server can't be reached, throws {@link DeckUnreachableException}. When the server refuses otherwise,
     * throws {@link DeckErrorException}.
     */
    public DeckLease lease(final DeckServerRef serverRef, final LeaseId leaseId) {
        try {
            return clientOf(serverRef).lease(leaseId);
        } catch (DeckLeaseGoneException exception) {
            throw new LeaseLostException(serverRef.name(), leaseId, exception);
        } catch (DeckConnectionException exception) {
            throw new DeckUnreachableException(
                    "DECK server " + serverRef.name() + " unreachable",
                    exception
            );
        } catch (DeckResponseException exception) {
            throw new DeckErrorException(exception.status(), exception.body(), exception);
        }
    }

    /**
     * Releases a lease on its server. If DECK can't confirm the release, logs why and retries it (see
     * {@link #retryLeaseEnds}).
     */
    public void releaseLease(final DeckServerRef serverRef, final LeaseId leaseId) {
        endLease(new LeaseEnd(serverRef, leaseId, LeaseEnd.Kind.RELEASE));
    }

    /**
     * Opens a streamed chat completion of {@code modelName} on {@code serverRef}, on lease {@code leaseId}. When the
     * server no longer has the lease, throws {@link LeaseLostException}. When the server can't be reached, throws
     * {@link DeckUnreachableException}. When the server refuses the request otherwise, throws
     * {@link DeckErrorException}.
     */
    public DeckChatStream openChatStream(
            final DeckServerRef serverRef,
            final LeaseId leaseId,
            final ModelName modelName,
            final ChatRequest chatRequest
    ) {
        try {
            return clientOf(serverRef).openChatStream(leaseId, modelName, chatRequest);
        } catch (DeckLeaseGoneException exception) {
            throw new LeaseLostException(serverRef.name(), leaseId, exception);
        } catch (DeckConnectionException exception) {
            throw new DeckUnreachableException(
                    "DECK server " + serverRef.name() + " unreachable",
                    exception
            );
        } catch (DeckResponseException exception) {
            throw new DeckErrorException(exception.status(), exception.body(), exception);
        }
    }

    /**
     * Evicts a lease on its server. If DECK can't confirm the eviction, logs why and retries it (see
     * {@link #retryLeaseEnds}).
     */
    public void evictLease(final DeckServerRef serverRef, final LeaseId leaseId) {
        endLease(new LeaseEnd(serverRef, leaseId, LeaseEnd.Kind.EVICT));
    }

    private void endLease(final LeaseEnd leaseEnd) {
        if (!confirmedByDeck(leaseEnd, true)) {
            unconfirmedLeaseEnds.add(leaseEnd);
        }
    }

    /** Retries each release or eviction that DECK hasn't confirmed, until DECK confirms it. */
    @Scheduled(fixedDelayString = "${dealer.timers.deck-refresh-millis}")
    public void retryLeaseEnds() {
        unconfirmedLeaseEnds.forEach(leaseEnd -> {
            if (confirmedByDeck(leaseEnd, false)) {
                unconfirmedLeaseEnds.remove(leaseEnd);
                log.info(
                        "DECK server {} confirmed the {} of lease {} on a retry",
                        leaseEnd.serverRef().name(),
                        leaseEnd.kind().noun,
                        leaseEnd.leaseId()
                );
            }
        });
    }

    /**
     * Asks DECK to end the lease. Whether DECK confirmed the end of the lease: DECK ended the lease, or answered 404
     * because the lease is already gone. Any other failure leaves the lease held on DECK. Such a failure is logged as a
     * warning on the first attempt, then at debug level while the lease end is retried.
     */
    private boolean confirmedByDeck(final LeaseEnd leaseEnd, final boolean firstAttempt) {
        final var serverName = leaseEnd.serverRef().name();
        try {
            switch (leaseEnd.kind()) {
                case RELEASE -> clientOf(leaseEnd.serverRef()).releaseLease(leaseEnd.leaseId());
                case EVICT -> clientOf(leaseEnd.serverRef()).evictLease(leaseEnd.leaseId());
            }
            return true;
        } catch (DeckResponseException exception) {
            if (exception.status() == NOT_FOUND.value()) {
                log.debug(
                        "Lease {} was already gone from DECK server {}",
                        leaseEnd.leaseId(),
                        serverName
                );
                return true;
            }
            logUnconfirmed(leaseEnd, firstAttempt, exception);
            return false;
        } catch (DeckConnectionException exception) {
            logUnconfirmed(leaseEnd, firstAttempt, exception);
            return false;
        }
    }

    private static void logUnconfirmed(
            final LeaseEnd leaseEnd,
            final boolean firstAttempt,
            final RuntimeException failure
    ) {
        if (firstAttempt) {
            log.warn(
                    "DECK server {} couldn't {} lease {}, which it keeps holding; retrying",
                    leaseEnd.serverRef().name(),
                    leaseEnd.kind().verb,
                    leaseEnd.leaseId(),
                    failure
            );
        } else {
            log.debug(
                    "DECK server {} still couldn't {} lease {}: {}",
                    leaseEnd.serverRef().name(),
                    leaseEnd.kind().verb,
                    leaseEnd.leaseId(),
                    failure.getMessage()
            );
        }
    }

    /** The release or eviction of a lease on its server. */
    private record LeaseEnd(DeckServerRef serverRef, LeaseId leaseId, Kind kind) {
        enum Kind {
            RELEASE("release", "release"),
            EVICT("evict", "eviction");

            private final String verb;
            private final String noun;

            Kind(final String verb, final String noun) {
                this.verb = verb;
                this.noun = noun;
            }
        }
    }
}
