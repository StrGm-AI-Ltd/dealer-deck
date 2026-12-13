package com.strgmai.deck.local.service;

import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static java.util.Objects.requireNonNullElse;

import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ProfileId;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A model instance as the LOCAL server knows it while it runs: its record's state, the lease using it, and whether a
 * start or a stop is under way. Not thread-safe: the server's lock guards it, as it guards the leases.
 */
final class LiveModelInstance {
    /** The states in which an instance can serve a lease, once it has loaded. */
    private static final Set<ModelInstanceState> SERVING_STATES = Set.of(PLANNED, STARTING, RUNNING);
    /** The states in which an idle instance may be stopped to make room. */
    private static final Set<ModelInstanceState> STOPPABLE_STATES = Set.of(STARTING, RUNNING);

    private final ProfileId profileId;
    private final List<ModelInstancePart> parts;
    private @Nullable ModelInstanceId id;
    private ModelInstanceState state;
    private @Nullable LeaseRecord lease;
    private Instant lastUsedAt;
    /** A start or a stop is under way, so reconciliation leaves the instance to it. */
    private boolean busy;

    private LiveModelInstance(
            final @Nullable ModelInstanceId id,
            final ProfileId profileId,
            final List<ModelInstancePart> parts,
            final ModelInstanceState state,
            final Instant lastUsedAt,
            final boolean busy
    ) {
        this.id = id;
        this.profileId = profileId;
        this.parts = List.copyOf(parts);
        this.state = state;
        this.lastUsedAt = lastUsedAt;
        this.busy = busy;
    }

    /** A new instance for {@code lease}, before its record exists: busy, since its start is under way. */
    static LiveModelInstance planned(
            final ProfileId profileId,
            final ModelInstancePart part,
            final LeaseRecord lease,
            final Instant now
    ) {
        final var instance = new LiveModelInstance(null, profileId, List.of(part), PLANNED, now, true);
        instance.lease = lease;
        return instance;
    }

    /**
     * An instance from its record, with no lease: leases don't outlive the server (#103). One never used counts as last
     * used when it was created.
     */
    static LiveModelInstance fromRecord(final ModelInstance modelInstance) {
        final var lastUsedAt = requireNonNullElse(modelInstance.lastUsedAt(), modelInstance.createdAt());
        return new LiveModelInstance(modelInstance.id(), modelInstance.profileId(), modelInstance.parts(), modelInstance.state(), lastUsedAt, false);
    }

    @Nullable ModelInstanceId id() {
        return id;
    }

    ProfileId profileId() {
        return profileId;
    }

    ModelInstanceState state() {
        return state;
    }

    @Nullable LeaseRecord lease() {
        return lease;
    }

    boolean isLeasedBy(final LeaseId leaseId) {
        return lease != null && lease.id().equals(leaseId);
    }

    Instant lastUsedAt() {
        return lastUsedAt;
    }

    boolean isBusy() {
        return busy;
    }

    List<ModelInstancePart> parts() {
        return parts;
    }

    /** The worker its MAIN part is on, which answers requests. */
    WorkerId mainWorkerId() {
        return parts.getFirst().workerId();
    }

    /** The memory it takes on {@code workerId}: its part there, if it has one. */
    long memoryOn(final WorkerId workerId) {
        return parts.stream()
                .filter(part -> part.workerId().equals(workerId))
                .mapToLong(ModelInstancePart::memoryBytes)
                .sum();
    }

    /** Whether a new lease on its profile may use it: it serves no lease, and it's planned, starting or running. */
    boolean isFree() {
        return lease == null && SERVING_STATES.contains(state);
    }

    /** Whether it may be stopped to make room: it serves no lease, nothing else is under way, and it's starting or running. */
    boolean isIdle() {
        return lease == null && !busy && STOPPABLE_STATES.contains(state);
    }

    /** Whether its memory is spoken for: a lease uses it, or a start or a stop is under way. */
    boolean holdsMemory() {
        return lease != null || busy;
    }

    void attach(final LeaseRecord newLease) {
        lease = newLease;
    }

    /** Its lease has ended: it goes on running, for the next lease on its profile. */
    void detach(final Instant now) {
        lease = null;
        lastUsedAt = now;
    }

    void markPlanned(final ModelInstanceId newId) {
        id = newId;
    }

    void setState(final ModelInstanceState newState) {
        state = newState;
    }

    /**
     * Takes its record's state, as reconciliation left it, when that's further along than what the server knows:
     * reconciliation finds an instance running, or gone, while the server may still think it's starting.
     */
    void catchUpWith(final ModelInstanceState recordState) {
        if (recordState.compareTo(state) > 0) {
            state = recordState;
        }
    }

    void startWork() {
        busy = true;
    }

    void finishWork() {
        busy = false;
    }
}
