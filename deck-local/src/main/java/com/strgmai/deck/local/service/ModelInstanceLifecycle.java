package com.strgmai.deck.local.service;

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

import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.model.ShortfallReason;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.ModelInstanceStartFailedException;
import com.strgmai.deck.local.exception.ModelInstanceStopFailedException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.local.service.capacity.LiveModelInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseEnded;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseFailed;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseMoved;
import com.strgmai.deck.local.service.capacity.ModelInstancePlacement;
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
 *   <li>If an instance fails to start, its lease fails with it.</li>
 *   <li>An instance being stopped keeps its memory until its worker has let it go, as one whose start failed does.</li>
 * </ul>
 * {@link LocalCapacity} makes the decisions, under the server's lock, from memory; recording and calling workers happen
 * here, outside it.
 */
final class ModelInstanceLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ModelInstanceLifecycle.class);

    private final LocalCapacity capacity;
    private final LocalProperties localProperties;
    private final ModelInstanceRepository modelInstanceRepository;
    private final WorkerPrograms workerPrograms;
    private final FreeMemoryReadings freeMemoryReadings;
    /** One start at a time on each worker (D411). */
    private final StartTurns startTurns = new StartTurns();

    ModelInstanceLifecycle(
            final LocalCapacity capacity,
            final LocalProperties localProperties,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final FreeMemoryReadings freeMemoryReadings
    ) {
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
                .uncaughtExceptionHandler(ModelInstanceLifecycle::logUnexpectedEnd)
                .start(() -> startModelInstance(instance, placement, profile, Set.of()));
    }

    /**
     * Waits, on a thread of its own, for {@code instance}, which reconciliation found starting on {@code worker}, to run
     * for {@code lease}; if it doesn't, the lease fails with it. The grant has begun the wait.
     */
    void awaitStartInBackground(
            final LeaseRecord lease,
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile
    ) {
        Thread.ofVirtual()
                .name("await-" + lease.id())
                .uncaughtExceptionHandler(ModelInstanceLifecycle::logUnexpectedEnd)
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
    private Optional<ShortfallReason> startInTurn(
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
        capacity.markStarting(instance);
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
    private Optional<ShortfallReason> realMemoryShortfall(
            final Worker worker,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims
    ) {
        final var freeMemory = freeMemoryReadings.read(worker);
        if (freeMemory.isEmpty()) {
            return Optional.of(new ShortfallReason(
                    "worker " + worker.name() + " gave no reading of its free memory"
            ));
        }
        final long neededMemory = instance.memoryOn(worker.id());
        final long memoryToFree = victims.stream()
                .mapToLong(victim -> victim.memoryOn(worker.id()))
                .sum();
        if (freeMemory.get().value() + memoryToFree >= neededMemory) {
            return empty();
        }
        return Optional.of(new ShortfallReason(
                "worker %s has %s bytes really free, and %s to free by stopping idle instances, less than the %s needed"
                        .formatted(worker.name(), freeMemory.get(), memoryToFree, neededMemory)
        ));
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
            final ShortfallReason shortfall
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final Set<WorkerId> workersNowTried = new HashSet<>(triedWorkers);
        workersNowTried.add(placement.worker().id());
        final var relocation = capacity.relocate(
                instance,
                placement,
                profile.id(),
                needs,
                workersNowTried,
                now()
        );
        switch (relocation) {
            case LeaseEnded() -> log.info(
                    "Instance {} of {} isn't started: its lease ended before its worker could take it",
                    instance.id(),
                    profile.id()
            );
            case LeaseFailed(var lease) -> log.warn(
                    "Lease {} on {} failed: no worker really has room for it; the last one tried: {}",
                    lease.id(),
                    profile.id(),
                    shortfall
            );
            case LeaseMoved(var lease, var nextInstance, var nextPlacement) -> {
                log.info(
                        "Lease {} on {} goes to worker {}: {}",
                        lease.id(),
                        profile.id(),
                        nextPlacement.worker().name(),
                        shortfall
                );
                startModelInstance(nextInstance, nextPlacement, profile, workersNowTried);
            }
        }
    }

    /**
     * What a worker is asked to start for {@code profile}: its whole model, by the name its workers' configuration gives
     * it, which a LOCAL profile keeps as its upstream model name (D403).
     */
    private static InferenceServerStartRequest startRequest(final ModelProfile profile) {
        return new InferenceServerStartRequest(
                MAIN,
                workerModelName(profile),
                profile.contextWindow(),
                Share.WHOLE,
                List.of()
        );
    }

    /** The name a LOCAL profile's workers give its model, which it keeps as its upstream model name (D403). */
    private static WorkerModelName workerModelName(final ModelProfile profile) {
        return new WorkerModelName(profile.upstreamModelName().value());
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
        final var runningServer = runningInferenceServer(worker, instance.id(), waitingSince);
        runningServer.ifPresent(inferenceServer -> markRunning(
                instance,
                worker,
                profile,
                waitingSince,
                addressOf(inferenceServer)
        ));
        return runningServer.isPresent();
    }

    /**
     * Asks {@code worker} once how its inference server for {@code instanceId} is doing: returns it if it runs, nothing
     * while it starts or its worker doesn't answer, until the load timeout after {@code waitingSince}; throws otherwise.
     */
    private Optional<InferenceServer> runningInferenceServer(
            final Worker worker,
            final ModelInstanceId instanceId,
            final Instant waitingSince
    ) {
        final var deadline = waitingSince.plus(localProperties.loadTimeout());
        final Optional<InferenceServer> foundInferenceServer;
        try {
            foundInferenceServer = workerPrograms.inferenceServerInstance(worker, instanceId);
        } catch (WorkerUnavailableException exception) {
            log.debug(
                    "Worker {} didn't say how instance {} is doing; asking again",
                    worker.name(),
                    instanceId,
                    exception
            );
            if (now().isAfter(deadline)) {
                throw new ModelInstanceStartFailedException(
                        instanceId,
                        "worker %s didn't answer within %s"
                                .formatted(worker.name(), localProperties.loadTimeout())
                );
            }
            return empty();
        }
        final var inferenceServer = foundInferenceServer.orElseThrow(
                () -> new ModelInstanceStartFailedException(
                        instanceId,
                        "worker " + worker.name() + " runs no inference server for it"
                )
        );
        // an expression, so a state the worker's API adds can't go unhandled
        return switch (inferenceServer.state()) {
            case RUNNING -> Optional.of(inferenceServer);
            case FAILED -> throw new ModelInstanceStartFailedException(
                    instanceId,
                    String.valueOf(inferenceServer.failure())
            );
            case STOPPING -> throw new ModelInstanceStartFailedException(
                    instanceId,
                    "its inference server is stopping"
            );
            case STARTING -> {
                if (now().isAfter(deadline)) {
                    throw new ModelInstanceStartFailedException(
                            instanceId,
                            "it didn't load within " + localProperties.loadTimeout()
                    );
                }
                yield empty();
            }
        };
    }

    private static InferenceServerAddress addressOf(final InferenceServer inferenceServer) {
        return requireNonNull(inferenceServer.address(), "a running inference server has an address");
    }

    /**
     * Records the instance running at {@code address}, and readies its lease. A record that reconciliation has already
     * marked RUNNING at that address counts too: both saw the same inference server run (#443). Throws if the record is
     * in any other state.
     */
    private void markRunning(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final Instant waitingSince,
            final InferenceServerAddress address
    ) {
        if (!modelInstanceRepository.markModelInstanceRunning(instance.id(), address)) {
            if (!isRecordedRunningAt(instance.id(), address)) {
                throw new ModelInstanceStartFailedException(
                        instance.id(),
                        "its record isn't STARTING, or RUNNING at " + address
                );
            }
            log.info(
                    "Instance {} was already recorded running at {}: reconciliation recorded it first",
                    instance.id(),
                    address
            );
        }
        capacity.markRunning(instance, address);
        log.info(
                "Instance {} of {} is running on worker {} at {}, after {} s of waiting",
                instance.id(),
                profile.id(),
                worker.name(),
                address,
                Duration.between(waitingSince, now()).toSeconds()
        );
    }

    /** Whether the instance's record says it runs at {@code address}, as reconciliation records it. */
    private boolean isRecordedRunningAt(
            final ModelInstanceId instanceId,
            final InferenceServerAddress address
    ) {
        return modelInstanceRepository.modelInstance(instanceId)
                .filter(record -> record.state() == RUNNING && address.equals(record.address()))
                .isPresent();
    }

    /** Stops an idle instance on {@code worker} and waits for its memory to be free. */
    private void stopToMakeRoom(final LiveModelInstance victim, final Worker worker) {
        recordStopping(victim.id());
        log.info("Stopping idle instance {} on worker {} to make room", victim.id(), worker.name());
        workerPrograms.stopInferenceServerInstance(worker, victim.id());
        if (!awaitGone(worker, victim.id())) {
            throw new ModelInstanceStopFailedException(
                    victim.id(),
                    "worker %s didn't let it go within %s"
                            .formatted(worker.name(), localProperties.stopTimeout())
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
        capacity.remove(instance);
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
        capacity.failStart(instance, victims, mayRun, now())
                .ifPresent(lease -> log.warn(
                        "Lease {} on {} failed with its instance",
                        lease.id(),
                        profile.id()
                ));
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
                capacity.refuse(worker.id(), profile.id());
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
        capacity.finishStart(instance);
    }

    /** Stops an instance on a disabled worker: reconciliation records its end once the worker has let it go. */
    void stopOnDisabledWorker(final LiveModelInstance instance) {
        final var worker = capacity.mainWorkerOf(instance);
        log.info("Stopping instance {}: its worker {} is disabled", instance.id(), worker.name());
        if (recordStopping(instance.id())) {
            stopAtNextChance(worker, instance.id());
        } else {
            capacity.remove(instance);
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
    boolean moveRecord(
            final ModelInstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to
    ) {
        return modelInstanceRepository.changeModelInstanceState(instanceId, from, to, now());
    }

    /**
     * Logs an exception that ended one of the lifecycle's threads, which nothing else handles: a bug, which an operator
     * must see in the log rather than on standard error.
     */
    private static void logUnexpectedEnd(final Thread thread, final Throwable exception) {
        log.error("Thread {} ended with an unexpected error", thread.getName(), exception);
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
