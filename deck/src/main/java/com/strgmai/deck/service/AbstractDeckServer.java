package com.strgmai.deck.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.RATE_LIMITED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.REQUEST_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNAVAILABLE;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNREADABLE;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.CHUNK;
import static java.lang.Math.max;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.ProviderErrorException;
import com.strgmai.deck.exception.ProviderErrorException.Reason;
import com.strgmai.deck.exception.ProviderStreamFailedException;
import com.strgmai.deck.exception.ProviderUnreachableException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseAcquisition;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.openai.client.OpenAiChatStream;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException;
import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import com.strgmai.openai.client.model.OpenAiChatEvent;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/**
 * What both DECK implementations share: the lease store, and the lease operations that don't depend on how a
 * server manages its capacity. One lock, {@link #lock}, guards the store, every lease's state and usage, and a
 * server's own capacity state, so a capacity check and the grant it allows happen together.
 */
public abstract class AbstractDeckServer implements DeckServer {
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
     * Relays an OpenAI-compatible server's streamed completion as lease {@code leaseRecord}'s chat: each event as the
     * server sent it, its chunks naming the served model, with the tokens it reports added to the lease's usage, or an
     * estimate from the characters when it reports none. {@code openStream} opens the server's stream, which
     * {@code serverLabel} names in errors, e.g. "Provider nebius".
     * <ul>
     * <li>A server that refuses the chat is a {@link ProviderErrorException}, and one that can't be reached a
     * {@link ProviderUnreachableException}.</li>
     * <li>A stream that breaks off, or ends before the completion does, is a {@link ProviderStreamFailedException} before
     * DECK has sent an event; after that, the status is sent, so it becomes an error event, and the stream ends without
     * {@code [DONE]} (#116).</li>
     * </ul>
     */
    protected ChatStream relayCompletion(
            final LeaseRecord leaseRecord,
            final ChatRequest chatRequest,
            final String serverLabel,
            final Supplier<OpenAiChatStream> openStream
    ) {
        final var upstreamEvents = openUpstreamStream(openStream);
        final var promptTokens = TokenEstimates.fromChars(chatRequest.promptChars());
        return out -> {
            boolean sawUsage = false;
            long completionChars = 0;
            boolean sentEvent = false;
            boolean completionEnded = false;
            try (upstreamEvents) {
                OpenAiChatEvent event;
                while ((event = nextEvent(upstreamEvents)) != null) {
                    final var usage = event.usage();
                    if (usage != null) {
                        sawUsage = true;
                        addUsage(leaseRecord, usage.promptTokens(), usage.cachedTokens(), usage.completionTokens(), false);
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
                    throw new ProviderStreamFailedException(serverLabel + "'s stream ended before the completion did");
                }
            } catch (ProviderStreamFailedException exception) {
                if (!sentEvent) {
                    throw exception;
                }
                out.write(DeckApiMapper.errorEvent(mapper, exception.getMessage(), "upstream_error").getBytes(UTF_8));
                out.flush();
            } finally {
                // no flush here: each event is flushed as it's written, and a flush with nothing sent would commit an
                // empty 200 before a failure's 502 could replace it
                if (!sawUsage) {
                    addUsage(leaseRecord, promptTokens, 0, TokenEstimates.fromChars(completionChars), true);
                }
            }
        };
    }

    /** {@code openStream}'s stream, with the client's failures as DECK's own. */
    private static OpenAiChatStream openUpstreamStream(final Supplier<OpenAiChatStream> openStream) {
        try {
            return openStream.get();
        } catch (OpenAiErrorResponseException exception) {
            throw new ProviderErrorException(
                    reasonOf(exception.reason()),
                    String.valueOf(exception.getMessage()),
                    exception.errorBody(),
                    exception.retryAfter(),
                    exception.getCause()
            );
        } catch (OpenAiUnreachableException exception) {
            throw new ProviderUnreachableException(String.valueOf(exception.getMessage()));
        }
    }

    /** The stream's next event, or null once it has ended; one that broke off is a {@link ProviderStreamFailedException}. */
    private static @Nullable OpenAiChatEvent nextEvent(final OpenAiChatStream upstreamEvents) {
        try {
            return upstreamEvents.nextEvent();
        } catch (OpenAiStreamBrokeOffException exception) {
            throw new ProviderStreamFailedException(String.valueOf(exception.getMessage()), exception);
        }
    }

    /** What the server's refusal means for DECK's caller. */
    private static Reason reasonOf(final OpenAiErrorResponseException.Reason reason) {
        return switch (reason) {
            case RATE_LIMITED -> RATE_LIMITED;
            case CREDENTIAL_REJECTED -> CREDENTIAL_REJECTED;
            case REQUEST_REJECTED -> REQUEST_REJECTED;
            case UNAVAILABLE -> UNAVAILABLE;
            case UNREADABLE -> UNREADABLE;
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
