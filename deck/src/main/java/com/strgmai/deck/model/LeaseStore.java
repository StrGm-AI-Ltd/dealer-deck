package com.strgmai.deck.model;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The leases a DECK server has granted, oldest first, and the only place a lease's state and usage are read or changed.
 * The server's lock guards them, as it guards the server's own capacity, so a capacity check and the grant it allows
 * happen together. Each method here takes that lock itself, so nothing reads or changes a lease without it; the server
 * holds the lock around a grant, which calls several of them.
 */
// TODO(#103): keep the leases in a persistent store, so a DECK restart doesn't lose them
public final class LeaseStore {
    /** The server's lock, which guards the leases, and the server's own capacity. */
    private final Object lock;
    /** Every lease granted, oldest first. */
    private final Map<LeaseId, LeaseRecord> leases = new LinkedHashMap<>();

    /** A store guarded by {@code lock}, the server's lock, which guards the server's own capacity too. */
    public LeaseStore(final Object lock) {
        this.lock = lock;
    }

    /** Stores a new lease of {@code sessionRef} on {@code profile}, in {@code state}: it keeps the profile, prices included. */
    public LeaseRecord register(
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

    /** The active lease {@code sessionRef} holds on {@code profileId}, if it holds one. */
    public Optional<LeaseRecord> activeLeaseOf(
            final ModelProfileId profileId,
            final SessionRef sessionRef
    ) {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(leaseRecord -> leaseRecord.active()
                            && leaseRecord.profileId().equals(profileId)
                            && leaseRecord.sessionRef().equals(sessionRef))
                    .findFirst();
        }
    }

    /** Lease {@code leaseId}, which must still be active, as a chat on it needs. */
    public LeaseRecord activeLease(final LeaseId leaseId) {
        synchronized (lock) {
            final var leaseRecord = leaseRecord(leaseId);
            if (!leaseRecord.active()) {
                throw new LeaseInactiveException(leaseId, leaseRecord.state());
            }
            return leaseRecord;
        }
    }

    /** The active leases, oldest first. */
    public List<LeaseRecord> activeLeases() {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(LeaseRecord::active)
                    .toList();
        }
    }

    /** The ids of the active leases on {@code profileId}, oldest first. */
    public List<LeaseId> activeLeaseIds(final ModelProfileId profileId) {
        synchronized (lock) {
            return leases.values().stream()
                    .filter(leaseRecord -> leaseRecord.active() && leaseRecord.profileId().equals(profileId))
                    .map(LeaseRecord::id)
                    .toList();
        }
    }

    /** Whether {@code leaseRecord} is still loading. */
    public boolean isLoading(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            return leaseRecord.state() == LOADING;
        }
    }

    /** A loading lease becomes ready, e.g. once its instance runs; one that ended while it loaded stays ended. */
    public void markReady(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            leaseRecord.markReady();
        }
    }

    /** Ends {@code leaseRecord} as {@code endState}, if it's active; one already ended stays as it is. */
    public void end(final LeaseRecord leaseRecord, final LeaseState endState) {
        synchronized (lock) {
            leaseRecord.end(endState);
        }
    }

    /** Releases lease {@code leaseId}, if it's active. */
    public void release(final LeaseId leaseId) {
        synchronized (lock) {
            leaseRecord(leaseId).end(RELEASED);
        }
    }

    /** Evicts lease {@code leaseId}, if it's active, and returns it as it is then. */
    public LeaseSnapshot evict(final LeaseId leaseId) {
        synchronized (lock) {
            final var leaseRecord = leaseRecord(leaseId);
            leaseRecord.end(EVICTED);
            return leaseRecord.snapshot();
        }
    }

    /** Adds a completion's tokens to {@code leaseRecord}; {@code estimated} when the server behind DECK reported none. */
    public void addUsage(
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

    /** {@code leaseRecord} as it is now, to read outside the lock. */
    public LeaseSnapshot snapshot(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            return leaseRecord.snapshot();
        }
    }

    /** Lease {@code leaseId} as it is now. */
    public LeaseSnapshot snapshot(final LeaseId leaseId) {
        synchronized (lock) {
            return leaseRecord(leaseId).snapshot();
        }
    }

    /** Every lease as it is now, oldest first. */
    public List<LeaseSnapshot> snapshots() {
        synchronized (lock) {
            return leases.values().stream()
                    .map(LeaseRecord::snapshot)
                    .toList();
        }
    }

    /** The active leases as they are now, oldest first: on {@code profileId} and of {@code sessionRef}, when given. */
    public List<LeaseSnapshot> activeSnapshots(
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

    private LeaseRecord leaseRecord(final LeaseId leaseId) {
        final var leaseRecord = leases.get(leaseId);
        if (leaseRecord == null) {
            throw new UnknownLeaseException(leaseId);
        }
        return leaseRecord;
    }
}
