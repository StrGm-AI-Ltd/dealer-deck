package com.strgmai.deck.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static java.lang.Math.max;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseAcquisition;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * What both DECK implementations share: the lease store, and the lease operations that don't depend on how a
 * server manages its capacity. One lock, {@link #lock}, guards the store, every lease's state and usage, and a
 * server's own capacity state, so a capacity check and the grant it allows happen together.
 */
public abstract class AbstractDeckServer implements DeckServer {
    private static final Logger log = LoggerFactory.getLogger(AbstractDeckServer.class);

    protected final DeckProperties properties;
    protected final ObjectMapper mapper;
    /**
     * Guards the lease store and a subclass's own capacity state (e.g. which profile each simulated worker has
     * loaded). A private object rather than this server's monitor, which any holder of the bean could lock.
     */
    protected final Object lock = new Object();
    /** Every lease this server has granted, oldest first. */
    // TODO(#103): keep the leases in a persistent store, so a DECK restart doesn't lose them
    private final Map<LeaseId, LeaseRecord> leases = new LinkedHashMap<>();

    protected AbstractDeckServer(final DeckProperties properties, final ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    private LeaseRecord leaseRecord(final LeaseId leaseId) {
        final var leaseRecord = leases.get(leaseId);
        if (leaseRecord == null) {
            throw new UnknownLeaseException(leaseId);
        }
        return leaseRecord;
    }

    /** The lease a chat request names, which must still be active. */
    protected LeaseRecord activeLeaseRecord(final LeaseId leaseId) {
        synchronized (lock) {
            final var leaseRecord = leaseRecord(leaseId);
            if (!leaseRecord.active()) {
                throw new LeaseInactiveException(leaseId, leaseRecord.state());
            }
            return leaseRecord;
        }
    }

    /** The active leases, oldest first. Their ids and profiles are safe to read without the lock: they never change. */
    protected List<LeaseRecord> activeLeaseRecords() {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(LeaseRecord::active)
                    .toList();
        }
    }

    /** The ids of the active leases on {@code profileId}. */
    protected List<LeaseId> activeLeaseIds(final ModelProfileId profileId) {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(leaseRecord -> leaseRecord.active() && leaseRecord.profileId().equals(profileId))
                    .map(LeaseRecord::id)
                    .toList();
        }
    }

    /**
     * Stores a new lease on {@code profile}, which keeps it with its prices in force. For {@link #grantLease}, which runs
     * under the lock.
     */
    protected LeaseRecord registerLease(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LeaseState state
    ) {
        synchronized (lock) {
            final var leaseRecord = new LeaseRecord(profile, sessionRef, state);
            leases.put(leaseRecord.id(), leaseRecord);
            return leaseRecord;
        }
    }

    /** A loading lease becomes ready, e.g. once a simulated load finishes. */
    protected void markReady(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            leaseRecord.markReady();
        }
    }

    protected boolean isLoading(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            return leaseRecord.state() == LOADING;
        }
    }

    /** Adds a completion's tokens to its lease; {@code estimated} when the provider sent no usage. */
    protected void addUsage(
            final LeaseRecord leaseRecord,
            final long promptTokens,
            final long cachedTokens,
            final long completionTokens,
            final boolean estimated
    ) {
        synchronized (lock) {
            leaseRecord.addUsage(promptTokens, cachedTokens, completionTokens, estimated);
        }
    }

    /**
     * Relays the completion streaming from the server behind DECK as lease {@code leaseRecord}'s chat, whatever API the
     * server speaks (D405): each event as its adapter hands it over. When the stream ends, the completion's usage is
     * added to the lease once: the last the server reported, since a usage report is the completion's total so far and
     * a server may report it on every chunk (#428), or an estimate from the characters when it reported none.
     * {@code serverLabel} names the server in errors, e.g. "Provider nebius".
     * <ul>
     * <li>The adapter has already turned a server that refuses the chat into a {@link UpstreamRefusedException}, and one
     * that can't be reached into a {@link UpstreamUnreachableException}, when it opened {@code upstreamChatStream}.</li>
     * <li>A stream that breaks off, or ends before the completion does, is a {@link UpstreamStreamFailedException} before
     * DECK has sent an event; after that, the status is sent, so it becomes an error event, and the stream ends without
     * {@code [DONE]} (#116).</li>
     * </ul>
     */
    protected ChatStream relayCompletion(
            final LeaseRecord leaseRecord,
            final ChatRequest chatRequest,
            final String serverLabel,
            final UpstreamChatStream upstreamChatStream
    ) {
        final var promptTokens = TokenEstimates.fromChars(chatRequest.promptChars());
        return out -> {
            UpstreamChatEvent.@Nullable Usage reportedUsage = null;
            long completionChars = 0;
            boolean sentEvent = false;
            boolean completionEnded = false;
            try (upstreamChatStream) {
                UpstreamChatEvent event;
                while ((event = upstreamChatStream.nextEvent()) != null) {
                    if (event.usage() != null) {
                        reportedUsage = event.usage();
                    }
                    completionChars += event.contentChars();
                    out.write(event.text().getBytes(UTF_8));
                    out.flush();
                    sentEvent = true;
                    if (event.kind() != CHUNK) {
                        completionEnded = true;
                    }
                }
                if (!completionEnded) {
                    throw new UpstreamStreamFailedException(serverLabel + "'s stream ended before the completion did");
                }
            } catch (UpstreamStreamFailedException exception) {
                if (!sentEvent) {
                    throw exception;
                }
                log.warn(
                        "A chat on lease {} ended with an error event: {}",
                        leaseRecord.id(),
                        exception.getMessage(),
                        exception
                );
                // TODO(#425): the error event in DEALER and DECK's own protocol, if they get one, rather than OpenAI's format
                out.write(DeckApiMapper.errorEvent(mapper, exception.getMessage(), "upstream_error").getBytes(UTF_8));
                out.flush();
            } finally {
                // no flush here: each event is flushed as it's written, and a flush with nothing sent would commit an
                // empty 200 before a failure's 502 could replace it
                if (reportedUsage != null) {
                    addUsage(
                            leaseRecord,
                            reportedUsage.promptTokens(),
                            reportedUsage.cachedTokens(),
                            reportedUsage.completionTokens(),
                            false
                    );
                } else {
                    addUsage(leaseRecord, promptTokens, 0, TokenEstimates.fromChars(completionChars), true);
                }
            }
        };
    }

    /** Every lease, oldest first. */
    protected List<LeaseSnapshot> allLeases() {
        synchronized (lock) {
            return leases.values().stream()
                    .map(LeaseRecord::snapshot)
                    .toList();
        }
    }

    /** What every lease has cost, each at the prices in force when it was granted. */
    // TODO(#104): a money amount with its currency, instead of a bare double
    protected double spendUsd() {
        return allLeases().stream()
                .mapToDouble(LeaseSnapshot::costUsd)
                .sum();
    }

    /** The most recent leases ({@code deck.recent-leases}), oldest first, for {@link #state()}. */
    protected List<LeaseSnapshot> recentLeases() {
        final var allLeases = allLeases();
        return allLeases.subList(
                max(0, allLeases.size() - properties.recentLeases()),
                allLeases.size()
        );
    }

    /**
     * Idempotent per session and profile: a session that already holds an active lease on the profile gets that
     * lease back, so retrying an acquisition whose response was lost doesn't grant a second lease, which nothing
     * would ever release (#65).
     */
    @Override
    public final LeaseAcquisition acquireLease(
            final ModelProfileId profileId,
            final SessionRef sessionRef
    ) {
        final var profile = profileOnOffer(profileId);
        synchronized (lock) {
            final var heldLeaseRecord = leases.values().stream()
                    .filter(leaseRecord -> leaseRecord.active() && leaseRecord.profileId().equals(profileId)
                            && leaseRecord.sessionRef().equals(sessionRef))
                    .findFirst();
            return heldLeaseRecord.isPresent() ? new LeaseAcquisition(heldLeaseRecord.get().snapshot(), false)
                    : new LeaseAcquisition(grantLease(profile, sessionRef).snapshot(), true);
        }
    }

    /**
     * Profile {@code profileId}, which must be on offer now; throws {@link UnknownProfileException}
     * if it isn't. It reads the database, so it runs before the lock is taken: on Java 21, a virtual thread that waits
     * for I/O inside {@code synchronized} keeps its carrier thread, and every request waiting for the lock would wait
     * for the database too.
     */
    protected abstract ModelProfile profileOnOffer(ModelProfileId profileId);

    /**
     * Grants a new lease on {@code profile} with {@link #registerLease}, or throws if it has no capacity. Runs under the
     * lock, so the capacity it checks can't change before the lease is stored; it never reads the database.
     */
    protected abstract LeaseRecord grantLease(ModelProfile profile, SessionRef sessionRef);

    @Override
    public LeaseSnapshot lease(final LeaseId leaseId) {
        synchronized (lock) {
            return leaseRecord(leaseId).snapshot();
        }
    }

    @Override
    public List<LeaseSnapshot> leases(
            final @Nullable ModelProfileId profileId,
            final @Nullable SessionRef sessionRef
    ) {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(LeaseRecord::active)
                    .filter(leaseRecord -> profileId == null || leaseRecord.profileId().equals(profileId))
                    .filter(leaseRecord -> sessionRef == null || sessionRef.equals(leaseRecord.sessionRef()))
                    .map(LeaseRecord::snapshot)
                    .toList();
        }
    }

    @Override
    public void releaseLease(final LeaseId leaseId) {
        synchronized (lock) {
            leaseRecord(leaseId).end(RELEASED);
        }
    }

    @Override
    public LeaseSnapshot evictLease(final LeaseId leaseId) {
        synchronized (lock) {
            final var leaseRecord = leaseRecord(leaseId);
            leaseRecord.end(EVICTED);
            return leaseRecord.snapshot();
        }
    }
}
