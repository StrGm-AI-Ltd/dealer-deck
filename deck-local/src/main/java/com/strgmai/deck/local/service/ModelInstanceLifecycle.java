package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.local.service.InstanceOperation.WAIT_FOR_START;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.ModelInstanceStartFailedException;
import com.strgmai.deck.local.exception.ModelInstanceStopFailedException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The life of the LOCAL server's model instances on their workers: a new instance's start, a wait for one found starting,
 * a stop to make room or to leave a disabled worker, and what follows a failed start.
 * <ul>
 *   <li>A worker takes one start at a time ({@link StartTurns}): in its turn, a start checks its part against a fresh
 *   reading of the worker's real free memory, crediting what stopping its victims frees. A worker that falls short, or
 *   gives no reading, isn't used for that lease, which goes to another worker, and fails only when none is left (D408,
 *   D411).</li>
 *   <li>A new instance is recorded, and committed, before any worker is asked to start it, so its parts are checked first
 *   and DECK finds it again after a restart.</li>
 *   <li>If an instance fails to start, its lease fails with it, as {@link #FAILED_LEASE_STATE}.</li>
 *   <li>An instance being stopped keeps its memory until its worker has let it go, as one whose start failed does.</li>
 * </ul>
 * The decisions are made under the server's lock, from memory; recording and calling workers happen outside it.
 */
final class ModelInstanceLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ModelInstanceLifecycle.class);

    /**
     * How a lease ends when its instance fails or goes. DECK's v0.5 API has no failed state yet, and DEALER places an
     * evicted lease's session again, which is what the domain model asks for a failed one.
     */
    // TODO(#175): FAILED, once DECK's API has it
    static final LeaseState FAILED_LEASE_STATE = EVICTED;

    /** The server's lock, which guards the leases, {@link #capacity} and every live instance. */
    private final Object lock;
    private final LocalCapacity capacity;
    private final LocalProperties localProperties;
    private final ModelInstanceRepository modelInstanceRepository;
    private final WorkerPrograms workerPrograms;
    private final FreeMemoryReadings freeMemoryReadings;
    /** One start at a time on each worker (D411). */
    private final StartTurns startTurns = new StartTurns();

    ModelInstanceLifecycle(
            final Object lock,
            final LocalCapacity capacity,
            final LocalProperties localProperties,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final FreeMemoryReadings freeMemoryReadings
    ) {
        this.lock = lock;
        this.capacity = capacity;
        this.localProperties = localProperties;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
        this.freeMemoryReadings = freeMemoryReadings;
    }

    /** Starts {@code instance}, reserved for {@code lease} at {@code placement}, on a thread of its own. */
    void startInBackground(
            final LeaseRecord lease,
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile
    ) {
        Thread.ofVirtual()
                .name("start-" + lease.id())
                .start(() -> startModelInstance(instance, placement, profile, Set.of()));
    }

    /**
     * Waits, on a thread of its own, for {@code instance}, which reconciliation found starting, to run for {@code lease};
     * if it doesn't, the lease fails with it. Under the lock.
     */
    void awaitStartInBackground(
            final LeaseRecord lease,
            final LiveModelInstance instance,
            final ModelProfile profile
    ) {
        instance.begin(WAIT_FOR_START);
        final var worker = capacity.mainWorkerOf(instance);
        Thread.ofVirtual()
                .name("await-" + lease.id())
                .start(() -> runOrFail(
                        instance,
                        worker,
                        profile,
                        List.of(),
                        () -> awaitRunning(instance, worker, profile)
                ));
    }

    /**
     * Starts a new instance on its placement's worker, in the background, outside the lock. A worker whose real free
     * memory falls short, or that gives no reading, isn't used for it: the lease goes to another worker, and fails only
     * when none is left (D408, D411). Once it runs, the worker's reading counts what it really takes.
     */
    private void startModelInstance(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile,
            final Set<WorkerId> triedWorkers
    ) {
        final var worker = placement.worker();
        final var shortfall = attemptOrFail(
                instance,
                worker,
                profile,
                placement.victims(),
                () -> startInTurn(instance, placement, profile)
        );
        if (shortfall.isPresent()) {
            placeElsewhere(instance, placement, profile, triedWorkers, shortfall.get());
            return;
        }
        freeMemoryReadings.read(worker);
    }

    /**
     * In its worker's turn (D411), held until the instance runs or the start fails: checks the worker's real free memory,
     * crediting what stopping the placement's victims will free, makes room, checks again, then records the instance,
     * starts it, and waits for it to run. Returns why the worker can't take it, before anything is recorded or started
     * there, if it can't.
     */
    private Optional<String> startInTurn(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile
    ) {
        final var worker = placement.worker();
        return startTurns.runInTurn(worker.id(), () -> {
            final var shortfall = realMemoryShortfall(worker, instance, placement.victims());
            if (shortfall.isPresent()) {
                return shortfall;
            }
            placement.victims().forEach(victim -> stopToMakeRoom(victim, worker));
            if (!placement.victims().isEmpty()) {
                final var shortfallAfterStops = realMemoryShortfall(worker, instance, List.of());
                if (shortfallAfterStops.isPresent()) {
                    return shortfallAfterStops;
                }
            }
            recordAndStart(instance, worker, profile);
            return empty();
        });
    }

    /** Records the new instance, and starts it on {@code worker}, then waits for it to run. */
    private void recordAndStart(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile
    ) {
        modelInstanceRepository.plan(instance.id(), profile.id(), instance.parts(), now());
        if (!moveRecord(instance.id(), PLANNED, STARTING)) {
            throw new ModelInstanceStartFailedException(
                    instance.id(),
                    "its record isn't PLANNED any more"
            );
        }
        synchronized (lock) {
            instance.setState(STARTING);
        }
        log.info(
                "Instance {} of {} is starting on worker {}",
                instance.id(),
                profile.id(),
                worker.name()
        );
        startOnWorker(worker, instance.id(), startRequest(profile));
        awaitRunning(instance, worker, profile);
    }

    /**
     * Why {@code worker} can't take {@code instance} now, by a fresh reading of its real free memory, crediting what
     * stopping {@code victims} will free; none if it can. A worker that gives no reading can't take it (D408, D411).
     */
    private Optional<String> realMemoryShortfall(
            final Worker worker,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims
    ) {
        final var freeMemory = freeMemoryReadings.read(worker);
        if (freeMemory.isEmpty()) {
            return Optional.of("worker " + worker.name() + " gave no reading of its free memory");
        }
        final long neededMemory = instance.memoryOn(worker.id());
        final long memoryToFree = victims.stream()
                .mapToLong(victim -> victim.memoryOn(worker.id()))
                .sum();
        if (freeMemory.get().value() + memoryToFree >= neededMemory) {
            return empty();
        }
        return Optional.of(
                "worker " + worker.name() + " has " + freeMemory.get() + " bytes really free, and "
                        + memoryToFree + " to free by stopping idle instances, "
                        + "less than the " + neededMemory + " needed"
        );
    }

    /**
     * Places {@code instance}'s lease on another worker, since {@code placement}'s couldn't take it ({@code shortfall}):
     * the reservation goes, the worker is left out of the lease's next placements, and the lease fails when no worker is
     * left (D408, D411). The victims are left as reconciliation finds them, as after a failed start. A lease that ended
     * meanwhile has nothing to place.
     */
    private void placeElsewhere(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile,
            final Set<WorkerId> triedWorkers,
            final String shortfall
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final Set<WorkerId> workersNowTried = new HashSet<>(triedWorkers);
        workersNowTried.add(placement.worker().id());
        final @Nullable LeaseRecord lease;
        @Nullable PlacedInstance next = null;
        synchronized (lock) {
            lease = instance.lease();
            capacity.remove(instance);
            placement.victims().forEach(LiveModelInstance::finishOperation);
            if (lease != null) {
                final var nextPlacement = capacity.placementFor(
                        profile.id(),
                        needs,
                        workersNowTried
                );
                if (nextPlacement.isEmpty()) {
                    lease.end(FAILED_LEASE_STATE);
                } else {
                    final var nextInstance = capacity.reserve(
                            nextPlacement.get(),
                            profile.id(),
                            needs.memoryBytes(),
                            lease,
                            now()
                    );
                    next = new PlacedInstance(nextInstance, nextPlacement.get());
                }
            }
        }
        if (lease == null) {
            log.info(
                    "Instance {} of {} isn't started: its lease ended before its worker could take it",
                    instance.id(),
                    profile.id()
            );
            return;
        }
        if (next == null) {
            log.warn(
                    "Lease {} on {} failed: no worker really has room for it; the last one tried: {}",
                    lease.id(),
                    profile.id(),
                    shortfall
            );
            return;
        }
        log.info(
                "Lease {} on {} goes to worker {}: {}",
                lease.id(),
                profile.id(),
                next.placement().worker().name(),
                shortfall
        );
        startModelInstance(next.instance(), next.placement(), profile, workersNowTried);
    }

    /** A new instance reserved for a lease, and where it goes. */
    private record PlacedInstance(LiveModelInstance instance, ModelInstancePlacement placement) {}

    /**
     * What a worker is asked to start for {@code profile}: its whole model, by the name its workers' configuration gives
     * it, which a LOCAL profile keeps as its upstream model name (D403).
     */
    private static InferenceServerStartRequest startRequest(final ModelProfile profile) {
        return new InferenceServerStartRequest(
                MAIN,
                new WorkerModelName(profile.upstreamModelName().value()),
                profile.contextWindow(),
                Share.WHOLE,
                List.of()
        );
    }

    /**
     * Asks {@code worker} to start the instance, and asks again once if it couldn't be reached or its answer was lost: a
     * start is safe to repeat. One it refused isn't asked again, since the answer would be the same (#410).
     */
    private void startOnWorker(
            final Worker worker,
            final ModelInstanceId instanceId,
            final InferenceServerStartRequest startRequest
    ) {
        try {
            workerPrograms.startInferenceServerInstance(worker, instanceId, startRequest);
        } catch (WorkerUnreachableException exception) {
            log.warn(
                    "Worker {} didn't confirm the start of instance {}; asking again",
                    worker.name(),
                    instanceId,
                    exception
            );
            pause(localProperties.readinessInterval());
            workerPrograms.startInferenceServerInstance(worker, instanceId, startRequest);
        }
    }

    /**
     * Waits for the instance's inference server to run, then records it and readies its lease; throws if it doesn't. Its
     * worker is asked at once, then every readiness interval: one found starting a while ago may run already.
     */
    private void awaitRunning(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile
    ) {
        final var waitingSince = now();
        while (!markRunningIfItRuns(instance, worker, profile, waitingSince)) {
            pause(localProperties.readinessInterval());
        }
    }

    /**
     * Asks {@code worker} once how the instance's inference server is doing. Records it running and returns true if it
     * runs; returns false while it starts, or its worker doesn't answer, until the load timeout after
     * {@code waitingSince}; throws otherwise.
     */
    private boolean markRunningIfItRuns(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final Instant waitingSince
    ) {
        final var deadline = waitingSince.plus(localProperties.loadTimeout());
        final Optional<InferenceServer> foundInferenceServer;
        try {
            foundInferenceServer = workerPrograms.inferenceServerInstance(worker, instance.id());
        } catch (WorkerUnavailableException exception) {
            log.debug(
                    "Worker {} didn't say how instance {} is doing; asking again",
                    worker.name(),
                    instance.id(),
                    exception
            );
            if (now().isAfter(deadline)) {
                throw new ModelInstanceStartFailedException(
                        instance.id(),
                        "worker " + worker.name() + " didn't answer within "
                                + localProperties.loadTimeout()
                );
            }
            return false;
        }
        final var inferenceServer = foundInferenceServer.orElseThrow(
                () -> new ModelInstanceStartFailedException(
                        instance.id(),
                        "worker " + worker.name() + " runs no inference server for it"
                )
        );
        // an expression, so a state the worker's API adds can't go unhandled
        return switch (inferenceServer.state()) {
            case RUNNING -> {
                markRunning(
                        instance,
                        worker,
                        profile,
                        waitingSince,
                        requireNonNull(
                                inferenceServer.address(),
                                "a running inference server has an address"
                        )
                );
                yield true;
            }
            case FAILED -> throw new ModelInstanceStartFailedException(
                    instance.id(),
                    String.valueOf(inferenceServer.failure())
            );
            case STOPPING -> throw new ModelInstanceStartFailedException(
                    instance.id(),
                    "its inference server is stopping"
            );
            case STARTING -> {
                if (now().isAfter(deadline)) {
                    throw new ModelInstanceStartFailedException(
                            instance.id(),
                            "it didn't load within " + localProperties.loadTimeout()
                    );
                }
                yield false;
            }
        };
    }

    private void markRunning(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final Instant waitingSince,
            final InferenceServerAddress address
    ) {
        if (!modelInstanceRepository.markModelInstanceRunning(instance.id(), address)) {
            throw new ModelInstanceStartFailedException(
                    instance.id(),
                    "its record isn't STARTING any more"
            );
        }
        synchronized (lock) {
            instance.markRunning(address);
            final var lease = instance.lease();
            if (lease != null) {
                lease.markReady();
            }
            instance.finishOperation();
        }
        log.info(
                "Instance {} of {} is running on worker {} at {}, after {} s of waiting",
                instance.id(),
                profile.id(),
                worker.name(),
                address,
                Duration.between(waitingSince, now()).toSeconds()
        );
    }

    /** Stops an idle instance on {@code worker} and waits for its memory to be free. */
    private void stopToMakeRoom(final LiveModelInstance victim, final Worker worker) {
        recordStopping(victim.id());
        log.info("Stopping idle instance {} on worker {} to make room", victim.id(), worker.name());
        workerPrograms.stopInferenceServerInstance(worker, victim.id());
        if (!awaitGone(worker, victim.id())) {
            throw new ModelInstanceStopFailedException(
                    victim.id(),
                    "worker " + worker.name() + " didn't let it go within "
                            + localProperties.stopTimeout()
            );
        }
        recordGone(victim);
        log.info("Instance {} on worker {} has stopped", victim.id(), worker.name());
    }

    /**
     * Records that an instance's inference server is being stopped, and returns true; or, for one no worker was asked to
     * start, returns false: one only planned is forgotten, and one whose plan was never recorded has nothing to forget. A
     * record that can't be written counts as stopping: reconciliation settles it.
     */
    private boolean recordStopping(final ModelInstanceId instanceId) {
        try {
            if (moveRecord(instanceId, STARTING, STOPPING)
                    || moveRecord(instanceId, RUNNING, STOPPING)) {
                return true;
            }
            return !modelInstanceRepository.forgetPlannedModelInstance(instanceId)
                    && modelInstanceRepository.modelInstance(instanceId).isPresent();
        } catch (RuntimeException recordFailure) {
            log.error(
                    "Instance {}'s stop couldn't be recorded; reconciliation will settle it",
                    instanceId,
                    recordFailure
            );
            return true;
        }
    }

    /**
     * Waits until {@code worker} has let an inference server go; false if it hasn't within the stop timeout. The worker
     * is asked at once, then every readiness interval.
     */
    private boolean awaitGone(final Worker worker, final ModelInstanceId instanceId) {
        final var deadline = now().plus(localProperties.stopTimeout());
        while (!isGone(worker, instanceId)) {
            if (now().isAfter(deadline)) {
                return false;
            }
            pause(localProperties.readinessInterval());
        }
        return true;
    }

    /**
     * Records that an instance's inference server has gone, and gives back its memory, which the board has let go; a record
     * that isn't STOPPING, or can't be written, is reconciliation's to settle.
     */
    private void recordGone(final LiveModelInstance instance) {
        try {
            if (!moveRecord(instance.id(), STOPPING, STOPPED)) {
                log.warn(
                        "Instance {}'s end wasn't recorded: its record isn't STOPPING; "
                                + "reconciliation will settle it",
                        instance.id()
                );
            }
        } catch (RuntimeException recordFailure) {
            log.error(
                    "Instance {}'s end couldn't be recorded; reconciliation will",
                    instance.id(),
                    recordFailure
            );
        }
        synchronized (lock) {
            capacity.remove(instance);
        }
    }

    /** Whether {@code worker} has let its inference server go; false if it didn't answer. */
    private boolean isGone(final Worker worker, final ModelInstanceId instanceId) {
        try {
            return workerPrograms.inferenceServerInstance(worker, instanceId).isEmpty();
        } catch (WorkerUnavailableException exception) {
            log.debug(
                    "Worker {} didn't say whether instance {} has stopped; asking again",
                    worker.name(),
                    instanceId,
                    exception
            );
            return false;
        }
    }

    /**
     * Runs a wait for a start in the background; if it fails, its lease fails and the instance is stopped
     * ({@link #failModelInstanceStart}).
     */
    private void runOrFail(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final Runnable work
    ) {
        attemptOrFail(instance, worker, profile, victims, () -> {
            work.run();
            return empty();
        });
    }

    /**
     * Runs a start, or a wait for one, in the background, and returns what it returns; if it fails, its lease fails, the
     * instance is stopped ({@link #failModelInstanceStart}), and it returns nothing. A broad catch: each instance's start
     * is work of its own.
     */
    private <T> Optional<T> attemptOrFail(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final Supplier<Optional<T>> attempt
    ) {
        try {
            return attempt.get();
        } catch (RuntimeException exception) {
            failModelInstanceStart(instance, worker, profile, victims, exception);
            return empty();
        }
    }

    /**
     * A start, or a wait for one, that failed. Its stop is recorded first, then its lease fails, so a lease seen failed
     * never has its instance recorded as starting (#399). Its memory stays taken until its worker has let it go: one that
     * doesn't say so in time leaves it stopping, for reconciliation. Its victims are left to reconciliation too.
     */
    private void failModelInstanceStart(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final RuntimeException exception
    ) {
        logStartFailure(worker, profile, exception);
        // a worker may run it unless none was asked to start it: its plan is forgotten now, or was never recorded
        final var mayRun = recordStopping(instance.id());
        final @Nullable LeaseRecord lease;
        synchronized (lock) {
            lease = instance.lease();
            if (lease != null) {
                lease.end(FAILED_LEASE_STATE);
                instance.detach(now());
            }
            if (mayRun) {
                instance.setState(STOPPING);
            } else {
                capacity.remove(instance);
            }
            victims.forEach(LiveModelInstance::finishOperation);
        }
        if (lease != null) {
            log.warn("Lease {} on {} failed with its instance", lease.id(), profile.id());
        }
        if (mayRun) {
            stopFailedInstance(instance, worker);
        }
    }

    /**
     * Logs why an instance of {@code profile} failed to start on {@code worker}. A worker that refused the start, or DECK's
     * key, needs an operator: the same start would fail again. One that refused the start isn't asked to start
     * {@code profile} again while the server runs, so the profile goes to other workers, or is hidden if none is left.
     */
    private void logStartFailure(
            final Worker worker,
            final ModelProfile profile,
            final RuntimeException exception
    ) {
        switch (exception) {
            case InferenceServerStartRefusedException refusal -> {
                synchronized (lock) {
                    capacity.refuse(worker.id(), profile.id());
                }
                log.error(
                        "Worker {} refused to start {} for {}: {}. DECK places {} on its other workers only until it "
                                + "restarts: fix the worker's configuration or the profile, then restart DECK",
                        worker.name(),
                        profile.upstreamModelName(),
                        profile.id(),
                        refusal.reason(),
                        profile.id(),
                        refusal
                );
            }
            case WorkerKeyRefusedException keyRefusal -> log.error(
                    "Worker {} refused DECK's key, so an instance of {} couldn't start: "
                            + "check its key file {} against the worker's key",
                    worker.name(),
                    profile.id(),
                    worker.keyFile(),
                    keyRefusal
            );
            default -> log.warn(
                    "An instance of {} on worker {} failed to start: {}",
                    profile.id(),
                    worker.name(),
                    exception.getMessage(),
                    exception
            );
        }
    }

    /**
     * Asks {@code worker} to stop a failed instance, and waits for it to be gone, to record its end and give back its
     * memory. If the worker can't be asked, or doesn't let it go in time, the instance is left stopping, with its memory
     * still taken: reconciliation asks again, and records its end once it has gone.
     */
    private void stopFailedInstance(final LiveModelInstance instance, final Worker worker) {
        try {
            workerPrograms.stopInferenceServerInstance(worker, instance.id());
            if (awaitGone(worker, instance.id())) {
                recordGone(instance);
                log.info("Instance {} on worker {} has stopped", instance.id(), worker.name());
                return;
            }
            log.warn(
                    "Instance {} on worker {} didn't stop within {}; reconciliation will ask again",
                    instance.id(),
                    worker.name(),
                    localProperties.stopTimeout()
            );
        } catch (WorkerUnavailableException stopFailure) {
            log.warn(
                    "Worker {} couldn't stop instance {}; reconciliation will ask again",
                    worker.name(),
                    instance.id(),
                    stopFailure
            );
        }
        synchronized (lock) {
            instance.finishOperation();
        }
    }

    /** Stops an instance on a disabled worker: reconciliation records its end once the worker has let it go. */
    void stopOnDisabledWorker(final LiveModelInstance instance) {
        final Worker worker;
        synchronized (lock) {
            worker = capacity.mainWorkerOf(instance);
        }
        log.info("Stopping instance {}: its worker {} is disabled", instance.id(), worker.name());
        if (recordStopping(instance.id())) {
            stopAtNextChance(worker, instance.id());
        } else {
            synchronized (lock) {
                capacity.remove(instance);
            }
        }
    }

    /** Asks {@code worker} to stop an inference server; if it can't, the next reconciliation asks again. */
    void stopAtNextChance(final Worker worker, final ModelInstanceId instanceId) {
        try {
            workerPrograms.stopInferenceServerInstance(worker, instanceId);
        } catch (WorkerUnavailableException exception) {
            log.warn(
                    "Worker {} couldn't stop inference server {}; the next reconciliation will ask again",
                    worker.name(),
                    instanceId,
                    exception
            );
        }
    }

    /** Moves instance {@code instanceId}'s record from {@code from} to {@code to}, now; false if it wasn't in {@code from}. */
    private boolean moveRecord(
            final ModelInstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to
    ) {
        return modelInstanceRepository.changeModelInstanceState(instanceId, from, to, now());
    }

    /** Waits {@code duration}; an interrupt ends the work it's part of, with the interrupt restored. */
    static void pause(final Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting", exception);
        }
    }
}
