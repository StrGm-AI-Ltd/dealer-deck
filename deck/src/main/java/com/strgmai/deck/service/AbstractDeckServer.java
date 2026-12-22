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
 * What every DECK implementation shares: the leases in {@link #leaseStore}, and the lease operations that don't depend
 * on how a server manages its capacity. {@link #lock} is the one lock that guards the leases and a server's own
 * capacity state. So a capacity check and the grant that it allows happen together. The lease store takes the lock
 * itself, and so does a server's capacity class. The server holds the lock around a grant, and around anything that it
 * does with both.
 */
public abstract class AbstractDeckServer implements DeckServer {
    private static final Logger log = LoggerFactory.getLogger(AbstractDeckServer.class);

    protected final DeckProperties properties;
    protected final ObjectMapper mapper;
    /**
     * Guards the leases and a subclass's own capacity state (for example, which profile each simulated worker has
     * loaded). It's a private object rather than this server's monitor, which any holder of the bean could lock.
     */
    protected final Object lock = new Object();
    /**
     * Every lease that this server has granted. It's the only place where a lease changes, and it takes {@link #lock}
     * itself.
     */
    protected final LeaseStore leaseStore = new LeaseStore(lock);

    protected AbstractDeckServer(final DeckProperties properties, final ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    /**
     * Relays the completion streaming from the server behind DECK as lease {@code leaseRecord}'s chat, whatever API the
     * server speaks (D405). It relays each event as the server's adapter hands it over.
     * <p>
     * When the stream ends, the completion's usage is added to the lease once. A server may report usage on every chunk
     * (#428), and each report is the completion's total so far. So the usage added is the last report, or an estimate
     * from the characters if the server reported none.
     * <p>
     * {@code serverLabel} names the server in errors, for example "Provider nebius".
     * <ul>
     * <li>When the adapter opened {@code upstreamChatStream}, it already turned a server that refuses the chat into an
     * {@link UpstreamRefusedException}. It turned a server that can't be reached into an
     * {@link UpstreamUnreachableException}.</li>
     * <li>A stream can break off, or end before the completion does. Before DECK has sent an event, that failure is an
     * {@link UpstreamStreamFailedException}. After DECK has sent an event, the status has been sent. So the failure
     * becomes an error event, and the stream ends without {@code [DONE]} (#116).</li>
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
                // TODO(#425): if DEALER and DECK get their own protocol, the error event in that protocol rather than
                // OpenAI's format
                out.write(DeckApiMapper.errorEvent(mapper, exception.getMessage(), "upstream_error").getBytes(UTF_8));
                out.flush();
            } finally {
                // no flush here: each event is flushed as it's written; with nothing sent, a flush would commit an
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
     * Idempotent per session and profile: a session that already holds an active lease on the profile gets that lease
     * back. So retrying an acquisition whose response was lost doesn't grant a second lease, which nothing would ever
     * release (#65).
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
     * Profile {@code profileId}, which must be on offer now; throws {@link UnknownProfileException} if it isn't. This
     * method reads the database, so it runs before the lock is taken. On Java 21, a virtual thread that waits for I/O
     * inside {@code synchronized} keeps its carrier thread. Every request that waits for the lock would then wait for
     * the database too.
     */
    protected abstract ModelProfile profileOnOffer(ModelProfileId profileId);

    /**
     * Grants a new lease on {@code profile} and registers it in {@link #leaseStore}. Throws if there's no capacity for
     * the lease. The lease store runs this method under the server's lock, so the capacity that the method checks can't
     * change before the lease is stored. The method never reads the database.
     */
    protected abstract LeaseRecord grantLease(ModelProfile profile, SessionRef sessionRef);

    /**
     * Throws unless this thread holds the server's lock. {@link #grantLease} starts with this check, since a grant must
     * run under the lock.
     */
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
