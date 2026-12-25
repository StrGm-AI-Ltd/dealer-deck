package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.local.service.capacity.InstanceOperation.START;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A model instance as the LOCAL server knows it while it runs: its record's state, the lease using it, and the operation
 * under way on it, if any. Every change to it is numbered, so reconciliation can tell whether it changed after the
 * records were read. Not thread-safe: the server's lock guards its state, its lease and its operation, as it guards the
 * leases, and only {@link LocalCapacity} reads or changes them, under that lock, so they're visible in this package only.
 * Its id, profile and parts are final, set when it's made, so anyone reads them without the lock.
 */
public final class LiveModelInstance {
    private final ChangeCounter changeCounter;
    private final ModelProfileId profileId;
    private final List<ModelInstancePart> parts;
    private final ModelInstanceId id;
    private ModelInstanceState state;
    /** Where its MAIN part answers, once it runs: from its record, or from its worker when it starts running. */
    private @Nullable InferenceServerAddress address;
    private @Nullable LeaseRecord lease;
    private Instant lastUsedAt;
    /** The session of the last lease it served while running, whose prompt its cache may still hold; none before one. */
    private @Nullable SessionRef lastSessionRef;
    /** The work under way on it, which reconciliation leaves it to; none when nothing is. */
    private @Nullable InstanceOperation operation;
    /** The number of its latest change. */
    private long lastChange;

    private LiveModelInstance(
            final ChangeCounter changeCounter,
            final ModelInstanceId id,
            final ModelProfileId profileId,
            final List<ModelInstancePart> parts,
            final ModelInstanceState state,
            final @Nullable InferenceServerAddress address,
            final Instant lastUsedAt,
            final @Nullable InstanceOperation operation
    ) {
        this.changeCounter = changeCounter;
        this.id = id;
        this.profileId = profileId;
        this.parts = List.copyOf(parts);
        this.state = state;
        this.address = address;
        this.lastUsedAt = lastUsedAt;
        this.operation = operation;
        this.lastChange = changeCounter.next();
    }

    /**
     * New instance {@code instanceId} for {@code lease}, before its record exists, with its start under way. DECK chooses
     * its id, so reconciliation knows it from the start.
     */
    static LiveModelInstance planned(
            final ChangeCounter changeCounter,
            final ModelInstanceId instanceId,
            final ModelProfileId profileId,
            final List<ModelInstancePart> parts,
            final LeaseRecord lease,
            final Instant now
    ) {
        final var instance = new LiveModelInstance(
                changeCounter,
                instanceId,
                profileId,
                parts,
                PLANNED,
                null,
                now,
                START
        );
        instance.lease = lease;
        return instance;
    }

    /**
     * An instance from its record, with no lease: leases don't outlive the server (#103). One never used counts as last
     * used when it was created.
     */
    static LiveModelInstance fromRecord(
            final ChangeCounter changeCounter,
            final ModelInstance modelInstance
    ) {
        final var lastUsedAt = requireNonNullElse(
                modelInstance.lastUsedAt(),
                modelInstance.createdAt()
        );
        return new LiveModelInstance(
                changeCounter,
                modelInstance.id(),
                modelInstance.profileId(),
                modelInstance.parts(),
                modelInstance.state(),
                modelInstance.address(),
                lastUsedAt,
                null
        );
    }

    public ModelInstanceId id() {
        return id;
    }

    public ModelProfileId profileId() {
        return profileId;
    }

    ModelInstanceState state() {
        return state;
    }

    @Nullable InferenceServerAddress address() {
        return address;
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

    /** Whether {@code sessionRef}'s lease was the last it served while running. */
    boolean wasLastUsedBy(final SessionRef sessionRef) {
        return sessionRef.equals(lastSessionRef);
    }

    /** Whether an operation is under way on it: a start, a wait for one, or a stop to make room. */
    boolean hasOperationUnderWay() {
        return operation != null;
    }

    public List<ModelInstancePart> parts() {
        return parts;
    }

    /** Whether it's split over several workers, whose parts reach each other over the link (D409, D429). */
    public boolean isSplit() {
        return parts.size() > 1;
    }

    /**
     * Its MAIN part, which answers requests: the first, since its parts come MAIN first (a record's, as
     * {@code ModelInstance} orders them; a split's, as {@code WorkerChoice} plans them).
     */
    public ModelInstancePart mainPart() {
        return parts.getFirst();
    }

    /** The worker its MAIN part is on, which answers requests. */
    public WorkerId mainWorkerId() {
        return mainPart().workerId();
    }

    /** The memory it takes on {@code workerId}: its part there, if it has one. */
    public long memoryOn(final WorkerId workerId) {
        return parts.stream()
                .filter(part -> part.workerId().equals(workerId))
                .mapToLong(part -> part.memoryBytes().value())
                .sum();
    }

    /**
     * Whether a new lease on its profile may use it: it serves no lease, and its state can serve one. A planned instance
     * serves only while its start is under way: a plan an earlier run left, which no worker was asked to start, never
     * runs (#412).
     */
    boolean isFree() {
        return lease == null && state.canServe() && (state != PLANNED || operation == START);
    }

    /** Whether it may be stopped to make room: it serves no lease, nothing else is under way, and its state can stop. */
    boolean isIdle() {
        return lease == null && operation == null && state.canMoveTo(STOPPING);
    }

    /** What choosing workers needs to know of it, copied: see {@link InstanceFacts}. */
    InstanceFacts facts() {
        return new InstanceFacts(
                id,
                profileId,
                parts,
                state,
                isFree(),
                isIdle(),
                hasOperationUnderWay(),
                lease == null ? null : lease.id(),
                lastUsedAt,
                lastSessionRef
        );
    }

    /** Whether it has changed since change number {@code change}: after reconciliation read the records, say. */
    boolean changedSince(final long change) {
        return lastChange > change;
    }

    /** {@code newLease} takes it; it must be free, or a second lease would share it. */
    void attach(final LeaseRecord newLease) {
        if (!isFree()) {
            throw new IllegalStateException(
                    "Instance %s can't take lease %s: it isn't free".formatted(id, newLease.id())
            );
        }
        lease = newLease;
        changed();
    }

    /**
     * Its lease has ended: it goes on running, for the next lease on its profile. If it ran, it remembers whose lease it
     * was: only then can its cache hold that session's prompt.
     */
    void detach(final Instant now) {
        final var endedLease = requireNonNull(lease, "only an instance with a lease is detached");
        if (state == RUNNING) {
            lastSessionRef = endedLease.sessionRef();
        }
        lease = null;
        lastUsedAt = now;
        changed();
    }

    void setState(final ModelInstanceState newState) {
        state = newState;
        changed();
    }

    /** Its worker runs it, and its MAIN part answers at {@code runningAt}. */
    void markRunning(final InferenceServerAddress runningAt) {
        state = RUNNING;
        address = runningAt;
        changed();
    }

    /** It takes its record's state and address: what reconciliation settled. */
    void follow(final ModelInstance record) {
        state = record.state();
        address = record.address();
        changed();
    }

    /** {@code newOperation} begins on it; one at a time, so beginning another while one is under way is a bug. */
    void begin(final InstanceOperation newOperation) {
        if (operation != null) {
            throw new IllegalStateException(
                    "Instance %s can't begin %s: %s is under way"
                            .formatted(id, newOperation, operation)
            );
        }
        operation = newOperation;
        changed();
    }

    /**
     * The operation under way on it, one of {@code expected}, has finished. Finishing another, or none, is a bug: it would
     * let reconciliation settle an instance whose work is still under way.
     */
    void finishOperation(final Set<InstanceOperation> expected) {
        if (operation == null || !expected.contains(operation)) {
            throw new IllegalStateException(
                    "Instance %s can't finish %s: %s is under way".formatted(id, expected, operation)
            );
        }
        operation = null;
        changed();
    }

    private void changed() {
        lastChange = changeCounter.next();
    }
}
