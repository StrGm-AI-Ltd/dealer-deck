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
 * A lease a DECK server has granted. Its id, profile and session never change: it keeps its profile, prices included,
 * as it was when the lease was granted, so a chat on it needs nothing from the database. Its state and usage do, and only
 * {@code AbstractDeckServer} changes or reads them, under its lock: this class isn't thread-safe on its own.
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

    public LeaseRecord(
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

    public LeaseState state() {
        return state;
    }

    public boolean active() {
        return state == LOADING || state == READY;
    }

    /** A loading lease becomes ready; a lease released or evicted while it loaded stays so. */
    public void markReady() {
        if (state == LOADING) {
            readyAt = now();
            state = READY;
        }
    }

    /** Ends an active lease as {@code endState} (released or evicted); an inactive one stays as it is. */
    public void end(final LeaseState endState) {
        if (active()) {
            state = endState;
        }
    }

    public void addUsage(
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
    public LeaseSnapshot snapshot() {
        return new LeaseSnapshot(id, profile.id(), state, sessionRef, createdAt, readyAt,
                new TokenUsage(promptTokens, cachedTokens, completionTokens, estimated), profile.prices());
    }
}
