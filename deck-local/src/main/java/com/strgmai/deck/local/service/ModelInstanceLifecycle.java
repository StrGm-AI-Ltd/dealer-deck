package com.strgmai.deck.local.service;

import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;

import com.strgmai.deck.local.model.HelperServer;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.model.ShortfallReason;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.ModelFilesMissingException;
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
import com.strgmai.deck.local.service.capacity.LocalCapacity.SplitMoved;
import com.strgmai.deck.local.service.capacity.ModelInstancePlacement;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
    private final WorkerReadings workerReadings;
    /** One start at a time on each worker (D411). */
    private final StartTurns startTurns = new StartTurns();

    ModelInstanceLifecycle(
            final LocalCapacity capacity,
            final LocalProperties localProperties,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final WorkerReadings workerReadings
    ) {
        this.capacity = capacity;
        this.localProperties = localProperties;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
        this.workerReadings = workerReadings;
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

    /** Starts {@code instance}, split over several workers and reserved for {@code lease}, on a thread of its own. */
    void startSplitInstanceInBackground(
            final LeaseRecord lease,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        log.info(
                "Lease {} on {} gets a new instance split over {} workers",
                lease.id(),
                profile.id(),
                instance.parts().size()
        );
        Thread.ofVirtual()
                .name("start-" + lease.id())
                .uncaughtExceptionHandler(ModelInstanceLifecycle::logUnexpectedEnd)
                .start(() -> startSplitInstance(instance, victims, profile, Set.of()));
    }

    /**
     * Starts a split instance in all its workers' turns (D415), stopping {@code victims} first to make room. If any part
     * fails, at its start or while it loads, the whole instance ends (D416): its lease fails, and its parts are stopped,
     * MAIN first (D402). A worker whose real free memory falls short, before anything is recorded or started, is left out,
     * with {@code triedWorkers}, and the split planned again without them; the lease fails only when no split is left
     * (D411).
     */
    private void startSplitInstance(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile,
            final Set<WorkerId> triedWorkers
    ) {
        final var workerIds = instance.parts().stream()
                .map(ModelInstancePart::workerId)
                .toList();
        try {
            startTurns.runInTurns(workerIds, () -> startSplitInstanceInTurns(instance, victims, profile))
                    .ifPresent(shortfall -> placeSplitElsewhere(instance, victims, profile, triedWorkers, shortfall));
        } catch (PartFailedException partFailure) {
            failModelInstanceStart(
                    instance,
                    partFailure.failedPart,
                    profile,
                    victims,
                    partFailure.cause
            );
        } catch (RuntimeException exception) {
            failModelInstanceStart(instance, null, profile, victims, exception);
        }
    }

    /** Why {@code worker} can't take its part of a split. */
    private record WorkerShortfall(Worker worker, ShortfallReason reason) {}

    /**
     * Plans {@code instance}'s split again without {@code shortfall}'s worker, nor {@code triedWorkers}, and starts the new
     * split, since that worker couldn't take its part (D411). The reservation goes; the lease fails when no split is left.
     * A lease that ended meanwhile has nothing to place.
     */
    private void placeSplitElsewhere(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile,
            final Set<WorkerId> triedWorkers,
            final WorkerShortfall shortfall
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final Set<WorkerId> workersNowTried = new HashSet<>(triedWorkers);
        workersNowTried.add(shortfall.worker().id());
        final var relocation = capacity.relocateSplit(
                instance,
                victims,
                profile.id(),
                workerModelName(profile),
                needs,
                workersNowTried,
                now()
        );
        switch (relocation) {
            case LeaseEnded() -> log.info(
                    "Split instance {} of {} isn't started: its lease ended before its workers could take it",
                    instance.id(),
                    profile.id()
            );
            case LeaseFailed(var lease) -> log.warn(
                    "Lease {} on {} failed: no split is left with room for it; the last worker tried: {}",
                    lease.id(),
                    profile.id(),
                    shortfall.reason()
            );
            case SplitMoved(var lease, var nextInstance, var nextVictims) -> {
                log.info(
                        "Lease {} on {} gets another split, without worker {}: {}",
                        lease.id(),
                        profile.id(),
                        shortfall.worker().name(),
                        shortfall.reason()
                );
                startSplitInstance(nextInstance, nextVictims, profile, workersNowTried);
            }
        }
    }

    /**
     * In all its workers' turns (D415): checks each part against a fresh reading of its worker's real free memory, then
     * records the instance with all its parts, starts each helper and waits for it to run, and starts the MAIN part with
     * their addresses and waits for it to run. The MAIN part's load is what fills every part's board, so the turns are
     * held until then. Returns why a worker can't take its part, before anything is recorded or started, if one can't.
     */
    private Optional<WorkerShortfall> startSplitInstanceInTurns(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        final var shortfall = partShortfall(instance, victims, profile);
        if (shortfall.isPresent()) {
            return shortfall;
        }
        if (!victims.isEmpty()) {
            victims.forEach(this::stopToMakeRoom);
            final var shortfallAfterStops = partShortfall(instance, List.of(), profile);
            if (shortfallAfterStops.isPresent()) {
                return shortfallAfterStops;
            }
        }
        modelInstanceRepository.plan(instance.id(), profile.id(), instance.parts(), now());
        if (!moveRecord(instance.id(), PLANNED, STARTING)) {
            throw new ModelInstanceStartFailedException(
                    instance.id(),
                    "its record isn't PLANNED any more"
            );
        }
        capacity.markStarting(instance);
        log.info(
                "Instance {} of {} is starting, split over {} workers",
                instance.id(),
                profile.id(),
                instance.parts().size()
        );
        final List<HelperServer> helpers = new ArrayList<>();
        instance.parts().stream()
                .filter(part -> part.role() == HELPER)
                .forEach(part -> helpers.add(startHelper(instance, profile, part)));
        final var mainPart = instance.mainPart();
        final var mainWorker = capacity.workerOf(mainPart);
        runOnPart(new FailedPart(mainWorker, MAIN), () -> {
            startOnWorker(mainWorker, instance.id(), mainRequest(profile, mainPart, helpers));
            awaitRunning(instance, mainWorker, profile);
        });
        return empty();
    }

    /**
     * The first of {@code instance}'s workers that can't take its part now, by a fresh reading of its real free memory,
     * crediting what stopping {@code victims} will free there (D411), and, for the MAIN part, of its models, which must
     * still include {@code profile}'s files (D419); none if all of them can.
     */
    private Optional<WorkerShortfall> partShortfall(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        return instance.parts().stream()
                .flatMap(part -> {
                    final var worker = capacity.workerOf(part);
                    return realMemoryShortfall(worker, instance, victims)
                            .or(() -> part.role() == MAIN
                                    ? modelFilesShortfall(worker, profile)
                                    : empty())
                            .map(reason -> new WorkerShortfall(worker, reason))
                            .stream();
                })
                .findFirst();
    }

    /**
     * Why {@code worker} can't take {@code profile}'s MAIN part now: its report, read afresh with its free memory, no
     * longer has the model's files (D419); none if it has them.
     */
    private Optional<ShortfallReason> modelFilesShortfall(
            final Worker worker,
            final ModelProfile profile
    ) {
        final var modelName = workerModelName(profile);
        if (capacity.holdsModelFiles(worker.id(), modelName)) {
            return empty();
        }
        return Optional.of(new ShortfallReason(
                "worker %s no longer holds the files of %s".formatted(worker.name(), modelName)
        ));
    }

    /** Starts a split's HELPER {@code part} on its worker and waits for it to run; returns where it listens, and its share. */
    private HelperServer startHelper(
            final LiveModelInstance instance,
            final ModelProfile profile,
            final ModelInstancePart part
    ) {
        final var worker = capacity.workerOf(part);
        return onPart(new FailedPart(worker, HELPER), () -> {
            startOnWorker(worker, instance.id(), helperRequest(profile, part));
            log.info("Instance {}'s helper is starting on worker {}", instance.id(), worker.name());
            return new HelperServer(awaitHelperRunning(worker, instance.id()), part.share());
        });
    }

    /** Runs {@code partWork} for a split's {@code part}, and returns what it returns; a failure names the part. */
    private static <T> T onPart(final FailedPart part, final Supplier<T> partWork) {
        try {
            return partWork.get();
        } catch (RuntimeException exception) {
            throw new PartFailedException(part, exception);
        }
    }

    /** Runs {@code partWork} for a split's {@code part}; a failure names the part. */
    private static void runOnPart(final FailedPart part, final Runnable partWork) {
        try {
            partWork.run();
        } catch (RuntimeException exception) {
            throw new PartFailedException(part, exception);
        }
    }

    /** The part of an instance whose start failed: its worker, and its role there (D424). */
    private record FailedPart(Worker worker, InstanceRole role) {}

    /** A split's part that failed: the failure of a split's start names the part it happened on. */
    private static final class PartFailedException extends RuntimeException {
        private final transient FailedPart failedPart;
        private final RuntimeException cause;

        PartFailedException(final FailedPart failedPart, final RuntimeException cause) {
            super(cause);
            this.failedPart = failedPart;
            this.cause = cause;
        }
    }

    /** Asks {@code worker} to stop its part of {@code instance}, and waits for it to go; false if it doesn't in time. */
    private boolean stopPart(final LiveModelInstance instance, final Worker worker) {
        try {
            workerPrograms.stopInferenceServerInstance(worker, instance.id());
            if (awaitGone(worker, instance.id())) {
                return true;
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
        return false;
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
        workerReadings.read(worker);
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
            final var shortfall = realMemoryShortfall(worker, instance, placement.victims())
                    .or(() -> modelFilesShortfall(worker, profile));
            if (shortfall.isPresent()) {
                return shortfall;
            }
            placement.victims().forEach(this::stopToMakeRoom);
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
     * stopping {@code victims} will free; none if it can. A worker that gives no reading of its status or its models
     * can't take it (D408, D411, D419).
     */
    private Optional<ShortfallReason> realMemoryShortfall(
            final Worker worker,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims
    ) {
        final var freeMemory = workerReadings.read(worker);
        if (freeMemory.isEmpty()) {
            return Optional.of(new ShortfallReason(
                    "worker " + worker.name() + " gave no reading of its free memory or its models"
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
                workerModelName(profile),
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

    /** What a split's HELPER {@code part} is asked to start: its share of the model's layers; a helper has no context. */
    private static InferenceServerStartRequest helperRequest(
            final ModelProfile profile,
            final ModelInstancePart part
    ) {
        return new InferenceServerStartRequest(HELPER, workerModelName(profile), null, part.share(), List.of());
    }

    /** What a split's MAIN {@code part} is asked to start: its share, its context window, and its running helpers. */
    private static InferenceServerStartRequest mainRequest(
            final ModelProfile profile,
            final ModelInstancePart part,
            final List<HelperServer> helpers
    ) {
        return new InferenceServerStartRequest(
                MAIN,
                workerModelName(profile),
                profile.contextWindow(),
                part.share(),
                helpers
        );
    }

    /** The name a LOCAL profile's workers give its model, which it keeps as its upstream model name (D403). */
    private static WorkerModelName workerModelName(final ModelProfile profile) {
        return profile.workerModelName()
                .orElseThrow(() -> new IllegalStateException(
                        "A profile on offer here has a worker's model name"
                ));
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

    /** Waits for {@code worker}'s HELPER part of {@code instanceId} to run, and returns where it listens; throws if it doesn't. */
    private InferenceServerAddress awaitHelperRunning(final Worker worker, final ModelInstanceId instanceId) {
        final var waitingSince = now();
        var helper = runningInferenceServer(worker, instanceId, waitingSince);
        while (helper.isEmpty()) {
            pause(localProperties.readinessInterval());
            helper = runningInferenceServer(worker, instanceId, waitingSince);
        }
        return addressOf(helper.get());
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

    /**
     * Stops an idle instance to make room, and waits for its memory to be free: every part, MAIN first (D402), as its
     * parts come, since a split instance can't lose one part and go on (D416).
     */
    private void stopToMakeRoom(final LiveModelInstance victim) {
        recordStopping(victim.id());
        log.info("Stopping idle instance {} to make room", victim.id());
        victim.parts().forEach(part -> {
            final var partWorker = capacity.workerOf(part);
            workerPrograms.stopInferenceServerInstance(partWorker, victim.id());
            if (!awaitGone(partWorker, victim.id())) {
                throw new ModelInstanceStopFailedException(
                        victim.id(),
                        "worker %s didn't let it go within %s"
                                .formatted(partWorker.name(), localProperties.stopTimeout())
                );
            }
        });
        recordGone(victim);
        log.info("Instance {} has stopped", victim.id());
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
        recordStopped(instance);
        capacity.remove(instance);
    }

    /** Records {@code instance} stopped, once its workers have let it go; a failure is left to reconciliation. */
    private void recordStopped(final LiveModelInstance instance) {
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
            failModelInstanceStart(
                    instance,
                    new FailedPart(worker, MAIN),
                    profile,
                    victims,
                    exception
            );
            return empty();
        }
    }

    /**
     * A start, or a wait for one, that failed; a split instance ends as a whole (D416). Its stop is recorded first, then
     * its lease fails, so a lease seen failed never has its instance recorded as starting (#399), then its parts are
     * stopped, MAIN first. Its memory stays taken until its workers have let it go: one that doesn't say so in time leaves
     * it stopping, for reconciliation. Its victims are left to reconciliation too. A failure on {@code failedWorker} is
     * logged as a start's failure there, so a worker that refused the start isn't asked to start the profile again while
     * the server runs; one that names no worker, say a record that can't be written, is logged as it is.
     */
    private void failModelInstanceStart(
            final LiveModelInstance instance,
            final @Nullable FailedPart failedPart,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final RuntimeException exception
    ) {
        if (failedPart != null
                && failedPart.role() == MAIN
                && exception instanceof ModelFilesMissingException) {
            relocateAfterMissingFiles(instance, failedPart.worker(), profile, victims, exception);
            return;
        }
        if (failedPart == null) {
            log.warn(
                    "An instance of {} on {} workers failed to start: {}",
                    profile.id(),
                    instance.parts().size(),
                    exception.getMessage(),
                    exception
            );
        } else {
            refuseIfTheSameStartWouldFailAgain(failedPart, profile, exception);
            logStartFailure(failedPart, profile, exception);
        }
        // a worker may run a part unless none was asked to start one: its plan is forgotten now, or was never recorded
        final var mayRun = recordStopping(instance.id());
        capacity.failStart(instance, victims, mayRun, now())
                .ifPresent(lease -> log.warn(
                        "Lease {} on {} failed with its instance",
                        lease.id(),
                        profile.id()
                ));
        if (mayRun) {
            stopFailedInstance(instance);
        }
    }

    /**
     * A MAIN start that {@code failedWorker} refused for want of the model's files, though its report had them a moment
     * before (D422): the instance ends, as a whole if split (D416), without refusing the worker, and its lease goes to
     * a new instance of the same kind on other workers rather than fail; it fails only when none is left.
     */
    private void relocateAfterMissingFiles(
            final LiveModelInstance instance,
            final Worker failedWorker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final RuntimeException exception
    ) {
        logStartFailure(new FailedPart(failedWorker, MAIN), profile, exception);
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var excludedWorkers = Set.of(failedWorker.id());
        // the parts go first, so the memory they held counts for the lease's next instance
        final var mayRun = recordStopping(instance.id());
        final var partsGone = !mayRun || stopParts(instance);
        if (mayRun && partsGone) {
            recordStopped(instance);
            log.info("Instance {} has stopped", instance.id());
        }
        if (instance.parts().size() == 1) {
            final var relocation = capacity.relocateFailedStart(
                    instance,
                    victims,
                    !partsGone,
                    profile.id(),
                    workerModelName(profile),
                    needs,
                    excludedWorkers,
                    now()
            );
            switch (relocation) {
                case LeaseEnded() -> log.info(
                        "Instance {} of {} ended with its lease",
                        instance.id(),
                        profile.id()
                );
                case LeaseFailed(var lease) -> log.warn(
                        "Lease {} on {} failed: no other worker can take it",
                        lease.id(),
                        profile.id()
                );
                case LeaseMoved(var lease, var nextInstance, var nextPlacement) -> {
                    log.info(
                            "Lease {} on {} goes to worker {}",
                            lease.id(),
                            profile.id(),
                            nextPlacement.worker().name()
                    );
                    startModelInstance(nextInstance, nextPlacement, profile, excludedWorkers);
                }
            }
        } else {
            final var relocation = capacity.relocateFailedSplitStart(
                    instance,
                    victims,
                    !partsGone,
                    profile.id(),
                    workerModelName(profile),
                    needs,
                    excludedWorkers,
                    now()
            );
            switch (relocation) {
                case LeaseEnded() -> log.info(
                        "Instance {} of {} ended with its lease",
                        instance.id(),
                        profile.id()
                );
                case LeaseFailed(var lease) -> log.warn(
                        "Lease {} on {} failed: no other split is left for it",
                        lease.id(),
                        profile.id()
                );
                case SplitMoved(var lease, var nextInstance, var nextVictims) -> {
                    log.info(
                            "Lease {} on {} gets another split, without worker {}",
                            lease.id(),
                            profile.id(),
                            failedWorker.name()
                    );
                    startSplitInstance(nextInstance, nextVictims, profile, excludedWorkers);
                }
            }
        }
    }


    /**
     * Keeps {@code failedPart}'s worker out of {@code profile}'s parts in that part's role while the server runs, when
     * it refused the start for a reason the same start would meet again, such as a model its configuration doesn't name
     * (#410, D424): those parts go to other workers, or the profile is hidden if none is left. A refusal for missing
     * model files isn't one, since a copy of the files lifts it (D422).
     */
    private void refuseIfTheSameStartWouldFailAgain(
            final FailedPart failedPart,
            final ModelProfile profile,
            final RuntimeException exception
    ) {
        if (exception instanceof InferenceServerStartRefusedException) {
            capacity.refuse(failedPart.worker().id(), profile.id(), failedPart.role());
        }
    }

    /**
     * Logs why an instance of {@code profile} failed to start on {@code worker}. A worker that refused the start, or DECK's
     * key, needs an operator: the same start would fail again. One without the model's files needs them put on it; until
     * then a start there fails the same way.
     */
    private void logStartFailure(
            final FailedPart failedPart,
            final ModelProfile profile,
            final RuntimeException exception
    ) {
        final var worker = failedPart.worker();
        switch (exception) {
            case InferenceServerStartRefusedException refusal -> log.error(
                    "Worker {} refused to start {} for {}: {}. DECK gives {}'s {} parts to its other workers "
                            + "only until it restarts: fix the worker's configuration or the profile, "
                            + "then restart DECK",
                    worker.name(),
                    profile.upstreamModelName(),
                    profile.id(),
                    refusal.reason(),
                    profile.id(),
                    failedPart.role().getValue(),
                    refusal
            );
            case ModelFilesMissingException missingFiles -> log.warn(
                    "Worker {} doesn't hold the files of {}, so an instance of {} couldn't start there: {}. "
                            + "Its lease goes to another worker if one can take it, and DECK may place it there "
                            + "again once the files are back",
                    worker.name(),
                    profile.upstreamModelName(),
                    profile.id(),
                    missingFiles.reason(),
                    missingFiles
            );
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
     * Stops every part of an instance whose start failed, MAIN first (D402), as its parts come, and records its end once
     * every worker has let its part go, which frees its memory. If a worker can't be asked, or doesn't let its part go in
     * time, the instance is left stopping, with its memory still taken: reconciliation asks again, and records its end once
     * it has gone.
     */
    private void stopFailedInstance(final LiveModelInstance instance) {
        if (stopParts(instance)) {
            recordGone(instance);
            log.info("Instance {} has stopped", instance.id());
            return;
        }
        capacity.finishStart(instance);
    }

    /** Asks each of {@code instance}'s workers to stop its part, MAIN first, and waits; true if all let go in time. */
    private boolean stopParts(final LiveModelInstance instance) {
        return instance.parts().stream()
                .map(part -> stopPart(instance, capacity.workerOf(part)))
                .reduce(true, Boolean::logicalAnd);
    }

    /**
     * Stops an instance on a disabled worker, every part, MAIN first (D402), as its parts come: a split instance with a part
     * there ends as a whole (D416). Reconciliation records its end once its workers have let it go.
     */
    void stopOnDisabledWorker(final LiveModelInstance instance) {
        log.info("Stopping instance {}: a worker it's on is disabled", instance.id());
        if (recordStopping(instance.id())) {
            instance.parts().forEach(part -> stopAtNextChance(capacity.workerOf(part), instance.id()));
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
