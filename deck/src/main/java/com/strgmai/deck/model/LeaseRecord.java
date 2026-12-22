package com.strgmai.deck.model;

import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static java.time.Instant.now;
import static java.util.UUID.randomUUID;

import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A lease that a DECK server has granted. Its id, profile and session never change, and anyone reads them without a
 * lock. The lease keeps its profile and prices as they were when the lease was granted, so a chat on it needs nothing
 * from the database.
 * <p>
 * The lease's state and usage change. Only {@link LeaseStore} creates a lease and reads or changes its state and usage,
 * under the server's lock. The state and usage are visible in this package only, since this class isn't thread-safe on
 * its own.
 */
public final class LeaseRecord {
    /** How many of a random UUID's characters a lease id keeps. */
    private static final int ID_LENGTH = 8;

    private final LeaseId id = new LeaseId(
            "lease-" + randomUUID().toString().substring(0, ID_LENGTH)
    );
    private final ModelProfile profile;
    private final SessionRef sessionRef;
    private final Instant createdAt = now();
    private LeaseState state;
    private @Nullable Instant readyAt;
    private long promptTokens;
    private long cachedTokens;
    private long completionTokens;
    private boolean estimated;

    LeaseRecord(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LeaseState state
    ) {
        this.profile = profile;
        this.sessionRef = sessionRef;
        this.state = state;
        if (state == READY) {
            readyAt = createdAt;
        }
    }

    public LeaseId id() {
        return id;
    }

    public ModelProfileId profileId() {
        return profile.id();
    }

    /** The profile as it was when the lease was granted. */
    public ModelProfile profile() {
        return profile;
    }

    public SessionRef sessionRef() {
        return sessionRef;
    }

    LeaseState state() {
        return state;
    }

    boolean active() {
        return state == LOADING || state == READY;
    }

    /** A loading lease becomes ready. A lease that was released or evicted while it loaded keeps its state. */
    void markReady() {
        if (state == LOADING) {
            readyAt = now();
            state = READY;
        }
    }

    /** Ends an active lease as {@code endState} (released or evicted). An inactive lease stays as it is. */
    void end(final LeaseState endState) {
        if (active()) {
            state = endState;
        }
    }

    void addUsage(
            final long promptTokens,
            final long cachedTokens,
            final long completionTokens,
            final boolean usageEstimated
    ) {
        this.promptTokens += promptTokens;
        this.cachedTokens += cachedTokens;
        this.completionTokens += completionTokens;
        estimated |= usageEstimated;
    }

    /** The lease as it is now, for reading outside the lock. */
    LeaseSnapshot snapshot() {
        return new LeaseSnapshot(
                id,
                profile.id(),
                state,
                sessionRef,
                createdAt,
                readyAt,
                new TokenUsage(promptTokens, cachedTokens, completionTokens, estimated),
                profile.prices()
        );
    }
}
