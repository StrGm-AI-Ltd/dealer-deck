package com.strgmai.deck.service;

import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static java.lang.Math.max;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseAcquisition;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseStore;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * What every DECK implementation shares: the leases, in {@link #leaseStore}, and the lease operations that don't depend
 * on how a server manages its capacity. One lock, {@link #lock}, guards the leases and a server's own capacity state, so
 * a capacity check and the grant it allows happen together. The lease store takes it itself, and so does a server's
 * capacity class; the server holds it around a grant, and around anything it does with both.
 */
public abstract class AbstractDeckServer implements DeckServer {
    private static final Logger log = LoggerFactory.getLogger(AbstractDeckServer.class);

    protected final DeckProperties properties;
    protected final ObjectMapper mapper;
    /**
     * Guards the leases and a subclass's own capacity state (e.g. which profile each simulated worker has loaded). A
     * private object rather than this server's monitor, which any holder of the bean could lock.
     */
    protected final Object lock = new Object();
    /** Every lease this server has granted, the only place a lease changes; it takes {@link #lock} itself. */
    protected final LeaseStore leaseStore = new LeaseStore(lock);

    protected AbstractDeckServer(final DeckProperties properties, final ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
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
                    leaseStore.addUsage(
                            leaseRecord,
                            reportedUsage.promptTokens(),
                            reportedUsage.cachedTokens(),
                            reportedUsage.completionTokens(),
                            false
                    );
                } else {
                    leaseStore.addUsage(
                            leaseRecord,
                            promptTokens,
                            0,
                            TokenEstimates.fromChars(completionChars),
                            true
                    );
                }
            }
        };
    }

    /** Every lease, oldest first. */
    protected List<LeaseSnapshot> allLeases() {
        return leaseStore.snapshots();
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
        return leaseStore.acquire(profile, sessionRef, this::grantLease);
    }

    /**
     * Profile {@code profileId}, which must be on offer now; throws {@link UnknownProfileException}
     * if it isn't. It reads the database, so it runs before the lock is taken: on Java 21, a virtual thread that waits
     * for I/O inside {@code synchronized} keeps its carrier thread, and every request waiting for the lock would wait
     * for the database too.
     */
    protected abstract ModelProfile profileOnOffer(ModelProfileId profileId);

    /**
     * Grants a new lease on {@code profile}, registered in {@link #leaseStore}, or throws if it has no capacity. The lease
     * store runs it under the server's lock, so the capacity it checks can't change before the lease is stored; it never
     * reads the database.
     */
    protected abstract LeaseRecord grantLease(ModelProfile profile, SessionRef sessionRef);

    /** Throws unless this thread holds the server's lock: {@link #grantLease} starts with it, since it must run under it. */
    protected final void requireLock() {
        if (!Thread.holdsLock(lock)) {
            throw new IllegalStateException("A lease's grant must run under the server's lock");
        }
    }

    @Override
    public LeaseSnapshot lease(final LeaseId leaseId) {
        return leaseStore.snapshot(leaseId);
    }

    @Override
    public List<LeaseSnapshot> leases(
            final @Nullable ModelProfileId profileId,
            final @Nullable SessionRef sessionRef
    ) {
        return leaseStore.activeSnapshots(profileId, sessionRef);
    }

    @Override
    public void releaseLease(final LeaseId leaseId) {
        leaseStore.release(leaseId);
    }

    @Override
    public LeaseSnapshot evictLease(final LeaseId leaseId) {
        return leaseStore.evict(leaseId);
    }
}
