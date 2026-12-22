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
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * The leases that a DECK server has granted, oldest first. This store is the only place where a lease's state and usage
 * are read or changed. It keeps the domain model's rule that a session has at most one live lease on a profile (#65),
 * and decides how a lease ends. The server's lock guards the leases, as it guards the server's own capacity, so a
 * capacity check and the grant that it allows happen together. Each method here takes that lock itself, and an
 * acquisition holds the lock around the grant.
 */
// TODO(#103): keep the leases in a persistent store, so a DECK restart doesn't lose them
public final class LeaseStore {
    /**
     * How a lease ends when its instance fails or goes. DECK's v0.5 API has no failed state yet. DEALER places an
     * evicted lease's session again, which is what the domain model asks for a failed lease.
     */
    // TODO(#175): FAILED, once DECK's API has it
    private static final LeaseState FAILED_LEASE_STATE = EVICTED;

    /** The server's lock, which guards the leases, and the server's own capacity. */
    private final Object lock;
    /** Every lease granted, oldest first. */
    private final Map<LeaseId, LeaseRecord> leases = new LinkedHashMap<>();

    /**
     * A store that {@code lock} guards. {@code lock} is the server's lock, and it guards the server's own capacity too.
     */
    public LeaseStore(final Object lock) {
        this.lock = lock;
    }

    /**
     * Acquires a lease of {@code sessionRef} on {@code profile}. If the session already holds a live lease on the
     * profile, that lease is the result. So a retried acquisition whose response was lost doesn't grant a second lease
     * (#65). Otherwise, the result is the lease that {@code grant} registers. {@code grant} runs under the lock, so the
     * capacity that it checks can't change before the lease is stored.
     */
    public LeaseAcquisition acquire(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final BiFunction<ModelProfile, SessionRef, LeaseRecord> grant
    ) {
        synchronized (lock) {
            final var heldLease = activeLeaseOf(profile.id(), sessionRef);
            if (heldLease.isPresent()) {
                return new LeaseAcquisition(heldLease.get().snapshot(), false);
            }
            return new LeaseAcquisition(grant.apply(profile, sessionRef).snapshot(), true);
        }
    }

    /**
     * Stores a new lease of {@code sessionRef} on {@code profile}, in {@code state}. The lease keeps the profile,
     * prices included. Throws if the session already holds a live lease on the profile, which {@link #acquire} would
     * have returned.
     */
    public LeaseRecord register(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LeaseState state
    ) {
        synchronized (lock) {
            if (activeLeaseOf(profile.id(), sessionRef).isPresent()) {
                throw new IllegalStateException(
                        "Session %s already holds a live lease on %s".formatted(sessionRef, profile.id())
                );
            }
            final var leaseRecord = new LeaseRecord(profile, sessionRef, state);
            leases.put(leaseRecord.id(), leaseRecord);
            return leaseRecord;
        }
    }


    /** Lease {@code leaseId}. It must still be active, as a chat on it needs. */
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
                    .filter(leaseRecord -> leaseRecord.active()
                            && leaseRecord.profileId().equals(profileId))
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

    /**
     * A loading lease becomes ready, for example once its instance runs. A lease that ended while it loaded stays
     * ended.
     */
    public void markReady(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            leaseRecord.markReady();
        }
    }

    /** {@code leaseRecord} fails with its instance, if it's active. A lease that has already ended stays as it is. */
    public void fail(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            leaseRecord.end(FAILED_LEASE_STATE);
        }
    }

    /** Evicts {@code leaseRecord}, if it's active: for example, when its instance's worker is disabled. */
    public void evict(final LeaseRecord leaseRecord) {
        synchronized (lock) {
            leaseRecord.end(EVICTED);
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

    /**
     * Adds a completion's tokens to {@code leaseRecord}; {@code estimated} when the server behind DECK reported none.
     */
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
                    .filter(leaseRecord -> profileId == null
                            || leaseRecord.profileId().equals(profileId))
                    .filter(leaseRecord -> sessionRef == null
                            || sessionRef.equals(leaseRecord.sessionRef()))
                    .map(LeaseRecord::snapshot)
                    .toList();
        }
    }

    /** The live lease that {@code sessionRef} holds on {@code profileId}, if it holds one. Under the lock. */
    private Optional<LeaseRecord> activeLeaseOf(
            final ModelProfileId profileId,
            final SessionRef sessionRef
    ) {
        return leases.values().stream()
                .filter(leaseRecord -> leaseRecord.active()
                        && leaseRecord.profileId().equals(profileId)
                        && leaseRecord.sessionRef().equals(sessionRef))
                .findFirst();
    }

    private LeaseRecord leaseRecord(final LeaseId leaseId) {
        final var leaseRecord = leases.get(leaseId);
        if (leaseRecord == null) {
            throw new UnknownLeaseException(leaseId);
        }
        return leaseRecord;
    }
}
