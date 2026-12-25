package com.strgmai.deck.local.service;

import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;
import static java.util.stream.Collectors.toSet;

import com.strgmai.deck.local.model.HelperServer;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.model.ShortfallReason;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.LinkDownException;
import com.strgmai.deck.local.exception.ModelFilesMissingException;
import com.strgmai.deck.local.exception.ModelInstanceStartFailedException;
import com.strgmai.deck.local.exception.ModelInstanceStopFailedException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.local.service.capacity.ExcludedWorkers;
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
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
    private final LifecycleThreads lifecycleThreads;
    /** One start at a time on each worker (D411). */
    private final StartTurns startTurns = new StartTurns();

    ModelInstanceLifecycle(
            final LocalCapacity capacity,
            final LocalProperties localProperties,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final WorkerReadings workerReadings,
            final LifecycleThreads lifecycleThreads
    ) {
        this.capacity = capacity;
        this.localProperties = localProperties;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
        this.workerReadings = workerReadings;
        this.lifecycleThreads = lifecycleThreads;
    }

    /** Starts {@code instance}, reserved for {@code lease} at {@code placement}, on a thread of its own. */
    void startInBackground(
            final LeaseRecord lease,
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile
    ) {
        lifecycleThreads.startThread(
                "start-" + lease.id(),
                () -> startModelInstance(instance, placement, profile, ExcludedWorkers.NONE)
        );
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
        lifecycleThreads.startThread(
                "await-" + lease.id(),
                () -> runOrFail(
                        instance,
                        worker,
                        profile,
                        List.of(),
                        () -> awaitRunning(instance, worker, profile)
                )
        );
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
        lifecycleThreads.startThread(
                "start-" + lease.id(),
                () -> startSplitInstance(instance, victims, profile, ExcludedWorkers.NONE)
        );
    }

    /**
     * Starts a split instance in all its workers' turns (D415), stopping {@code victims} first to make room. If any
     * part fails, at its start or while it loads, the whole instance ends (D416): its lease fails, and its parts are
     * stopped, MAIN first (D402). A worker that can't take its part, before anything is recorded or started, joins
     * {@code excludedWorkers}, out of the parts it can't take, and the split is planned again without it there; the
     * lease fails only when no split is left (D411).
     */
    private void startSplitInstance(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile,
            final ExcludedWorkers excludedWorkers
    ) {
        final var workerIds = instance.parts().stream()
                .map(ModelInstancePart::workerId)
                .toList();
        try {
            startTurns.runInTurns(workerIds, () -> startSplitInstanceInTurns(instance, victims, profile))
                    .ifPresent(shortfall -> placeSplitElsewhere(
                            instance,
                            victims,
                            profile,
                            excludedWorkers,
                            shortfall
                    ));
        } catch (PartFailedException partFailure) {
            failModelInstanceStart(
                    instance,
                    partFailure.failedPart,
                    profile,
                    victims,
                    excludedWorkers,
                    partFailure.cause
            );
        } catch (RuntimeException exception) {
            failModelInstanceStart(instance, null, profile, victims, excludedWorkers, exception);
        }
    }

    /** What a worker lacks to take its part now, which says the parts it's left out of (D411, D419, D429). */
    private enum UnmetNeed {
        /** Room: real free memory, or a reading of it. The worker can't take any part of the instance. */
        ROOM,
        /** The model's files, which only the MAIN part reads: the worker may still take a HELPER part (D421). */
        MODEL_FILES,
        /** A link that is up, which every part of a split needs: the worker can't take any part of it (D429). */
        LINK;

        /** {@code excludedWorkers}, and {@code workerId}, out of the parts that a worker lacking this can't take. */
        ExcludedWorkers leaveOut(final ExcludedWorkers excludedWorkers, final WorkerId workerId) {
            return switch (this) {
                case MODEL_FILES -> excludedWorkers.withMainPartOf(workerId);
                case ROOM, LINK -> excludedWorkers.withEveryPartOf(workerId);
            };
        }

        /** The parts that a worker lacking this is left out of, as a log line says it. */
        String partsLeftOut() {
            return switch (this) {
                case MODEL_FILES -> "in its MAIN part";
                case ROOM, LINK -> "in any part";
            };
        }
    }

    /** Why {@code worker} can't take its part now: what it lacks, {@code unmetNeed}, and in words, {@code reason}. */
    private record WorkerShortfall(Worker worker, UnmetNeed unmetNeed, ShortfallReason reason) {
        /** {@code excludedWorkers}, and this worker, out of the parts it can't take. */
        ExcludedWorkers addedTo(final ExcludedWorkers excludedWorkers) {
            return unmetNeed.leaveOut(excludedWorkers, worker.id());
        }
    }

    /**
     * Plans {@code instance}'s split again, and starts the new split, since {@code shortfall}'s worker couldn't take
     * its part (D411): that worker joins {@code excludedWorkers}, out of every part, or only the MAIN part if it lacks
     * the model's files, since it may still help (D419, D421). The reservation goes; the lease fails when no split is
     * left. A lease that ended meanwhile has nothing to place.
     */
    private void placeSplitElsewhere(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile,
            final ExcludedWorkers excludedWorkers,
            final WorkerShortfall shortfall
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var excludedWorkersNow = shortfall.addedTo(excludedWorkers);
        final var relocationResult = capacity.relocateSplit(
                instance,
                victims,
                profile.id(),
                workerModelName(profile),
                needs,
                excludedWorkersNow,
                now()
        );
        switch (relocationResult) {
            case LeaseEnded() -> log.info(
                    "Split instance {} of {} isn't started: its lease ended before its workers could take it",
                    instance.id(),
                    profile.id()
            );
            case LeaseFailed(var lease) -> log.warn(
                    "Lease {} on {} failed: no split is left that its workers can take now; the last worker tried: {}",
                    lease.id(),
                    profile.id(),
                    shortfall.reason()
            );
            case SplitMoved(var lease, var nextInstance, var nextVictims) -> {
                log.info(
                        "Lease {} on {} gets another split: {}",
                        lease.id(),
                        profile.id(),
                        shortfall.reason()
                );
                startSplitInstance(nextInstance, nextVictims, profile, excludedWorkersNow);
            }
        }
    }

    /**
     * In all its workers' turns (D415): checks each part against a fresh report from its worker (its real free memory,
     * and the MAIN part's model files), then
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
        runOnPart(new PartOnWorker(mainWorker, MAIN), () -> {
            startOnWorker(mainWorker, instance.id(), mainRequest(profile, mainPart, helpers));
            awaitRunning(instance, mainWorker, profile);
        });
        return empty();
    }

    /** The first of {@code instance}'s workers that can't take its part now, and why; none if all of them can. */
    private Optional<WorkerShortfall> partShortfall(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        return instance.parts().stream()
                .flatMap(part -> shortfallOf(part, instance, victims, profile).stream())
                .findFirst();
    }

    /**
     * Why {@code part}'s worker can't take it now: see
     * {@link #shortfallOf(Worker, InstanceRole, LiveModelInstance, List, ModelProfile)}.
     */
    private Optional<WorkerShortfall> shortfallOf(
            final ModelInstancePart part,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        return shortfallOf(capacity.workerOf(part), part.role(), instance, victims, profile);
    }

    /**
     * Why {@code worker} can't take {@code instance}'s part in {@code role} now, by a report it gives now: its real
     * free memory, crediting what stopping {@code victims} will free there (D411), and, for the MAIN part, its models,
     * which must still include {@code profile}'s files (D419); none if it can. A split's part also needs the worker's
     * link up (D429). A worker that gives no report can't take any part (D408). The check uses the report itself, not
     * the server's view, which reconciliation may change meanwhile.
     */
    private Optional<WorkerShortfall> shortfallOf(
            final Worker worker,
            final InstanceRole role,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfile profile
    ) {
        final var report = workerReadings.read(worker);
        if (report.isEmpty()) {
            return Optional.of(new WorkerShortfall(worker, UnmetNeed.ROOM, new ShortfallReason(
                    "worker " + worker.name() + " gave no reading of its free memory or its models"
            )));
        }
        if (instance.isSplit() && report.get().reading().linkState() != UP) {
            return Optional.of(new WorkerShortfall(worker, UnmetNeed.LINK, new ShortfallReason(
                    "worker " + worker.name() + "'s link is down, so it takes no part in a split"
            )));
        }
        final var memoryShortfall = realMemoryShortfall(
                worker,
                report.get().reading().freeMemory(),
                instance,
                victims
        );
        if (memoryShortfall.isPresent() || role == HELPER) {
            return memoryShortfall
                    .map(reason -> new WorkerShortfall(worker, UnmetNeed.ROOM, reason));
        }
        return modelFilesShortfall(worker, report.get().modelFiles(), profile);
    }

    /** Why {@code worker} can't take {@code profile}'s MAIN part: {@code modelFiles} lack its files; none if not. */
    private static Optional<WorkerShortfall> modelFilesShortfall(
            final Worker worker,
            final WorkerModelFiles modelFiles,
            final ModelProfile profile
    ) {
        final var modelName = workerModelName(profile);
        if (modelFiles.holds(modelName)) {
            return empty();
        }
        return Optional.of(new WorkerShortfall(worker, UnmetNeed.MODEL_FILES, new ShortfallReason(
                "worker %s no longer holds the files of %s".formatted(worker.name(), modelName)
        )));
    }

    /** Starts a split's HELPER {@code part} on its worker and waits for it to run; returns where it listens, and its share. */
    private HelperServer startHelper(
            final LiveModelInstance instance,
            final ModelProfile profile,
            final ModelInstancePart part
    ) {
        final var worker = capacity.workerOf(part);
        return onPart(new PartOnWorker(worker, HELPER), () -> {
            startOnWorker(worker, instance.id(), helperRequest(profile, part));
            log.info("Instance {}'s helper is starting on worker {}", instance.id(), worker.name());
            return new HelperServer(awaitHelperRunning(worker, instance.id()), part.share());
        });
    }

    /** Runs {@code partWork} for a split's part, {@code partOnWorker}, and returns its result; a failure names it. */
    private static <T> T onPart(final PartOnWorker partOnWorker, final Supplier<T> partWork) {
        try {
            return partWork.get();
        } catch (RuntimeException exception) {
            throw new PartFailedException(partOnWorker, exception);
        }
    }

    /** Runs {@code partWork} for a split's part, {@code partOnWorker}; a failure names it. */
    private static void runOnPart(final PartOnWorker partOnWorker, final Runnable partWork) {
        try {
            partWork.run();
        } catch (RuntimeException exception) {
            throw new PartFailedException(partOnWorker, exception);
        }
    }

    /** A part of an instance as a start sees it: its worker, and its role there, which a failure names (D424). */
    private record PartOnWorker(Worker worker, InstanceRole role) {}

    /** A split's part that failed: the failure of a split's start names the part it happened on. */
    private static final class PartFailedException extends RuntimeException {
        private final transient PartOnWorker failedPart;
        private final RuntimeException cause;

        PartFailedException(final PartOnWorker failedPart, final RuntimeException cause) {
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
     * memory falls short, that gives no reading, or whose model files have gone, isn't used for it: it joins
     * {@code excludedWorkers}, the lease goes to another worker, and fails only when none is left (D408, D411, D419).
     * Once it runs, the worker's reading counts what it really takes.
     */
    private void startModelInstance(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile,
            final ExcludedWorkers excludedWorkers
    ) {
        final var worker = placement.worker();
        final var shortfall = attemptOrFail(
                instance,
                worker,
                profile,
                placement.victims(),
                excludedWorkers,
                () -> startInTurn(instance, placement, profile)
        );
        if (shortfall.isPresent()) {
            placeElsewhere(instance, placement, profile, excludedWorkers, shortfall.get());
            return;
        }
        workerReadings.read(worker);
    }

    /**
     * In its worker's turn (D411), held until the instance runs or the start fails: checks a report the worker gives
     * now (its real free memory, crediting what stopping the placement's victims will free, and the model's files),
     * makes room, checks again, then records the instance, starts it, and waits for it to run. Returns why the worker
     * can't take it, before anything is recorded or started there, if it can't.
     */
    private Optional<WorkerShortfall> startInTurn(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile
    ) {
        final var worker = placement.worker();
        return startTurns.runInTurn(worker.id(), () -> {
            final var shortfall = shortfallOf(worker, MAIN, instance, placement.victims(), profile);
            if (shortfall.isPresent()) {
                return shortfall;
            }
            placement.victims().forEach(this::stopToMakeRoom);
            if (!placement.victims().isEmpty()) {
                final var shortfallAfterStops = shortfallOf(
                        worker,
                        MAIN,
                        instance,
                        List.of(),
                        profile
                );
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
     * Why {@code worker}, with {@code freeMemory} really free, can't take its part of {@code instance}, crediting what
     * stopping {@code victims} will free; none if it can (D408, D411).
     */
    private static Optional<ShortfallReason> realMemoryShortfall(
            final Worker worker,
            final FreeMemoryBytes freeMemory,
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims
    ) {
        final long neededMemory = instance.memoryOn(worker.id());
        final long memoryToFree = victims.stream()
                .mapToLong(victim -> victim.memoryOn(worker.id()))
                .sum();
        if (freeMemory.value() + memoryToFree >= neededMemory) {
            return empty();
        }
        return Optional.of(new ShortfallReason(
                "worker %s has %s bytes really free, and %s to free by stopping idle instances, less than the %s needed"
                        .formatted(worker.name(), freeMemory, memoryToFree, neededMemory)
        ));
    }

    /**
     * Places {@code instance}'s lease on another worker, since {@code placement}'s couldn't take it
     * ({@code shortfall}): the reservation goes, the worker joins {@code excludedWorkers} for the lease's next
     * placements, and the lease fails when no worker is left (D408, D411). The victims are left as reconciliation finds
     * them, as after a failed start. A lease that ended meanwhile has nothing to place.
     */
    private void placeElsewhere(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfile profile,
            final ExcludedWorkers excludedWorkers,
            final WorkerShortfall shortfall
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var excludedWorkersNow = shortfall.addedTo(excludedWorkers);
        final var relocationResult = capacity.relocate(
                instance,
                placement,
                profile.id(),
                workerModelName(profile),
                needs,
                excludedWorkersNow,
                now()
        );
        switch (relocationResult) {
            case LeaseEnded() -> log.info(
                    "Instance {} of {} isn't started: its lease ended before its worker could take it",
                    instance.id(),
                    profile.id()
            );
            case LeaseFailed(var lease) -> log.warn(
                    "Lease {} on {} failed: no worker can take it now; the last one tried: {}",
                    lease.id(),
                    profile.id(),
                    shortfall.reason()
            );
            case LeaseMoved(var lease, var nextInstance, var nextPlacement) -> {
                log.info(
                        "Lease {} on {} goes to worker {}: {}",
                        lease.id(),
                        profile.id(),
                        nextPlacement.worker().name(),
                        shortfall.reason()
                );
                startModelInstance(nextInstance, nextPlacement, profile, excludedWorkersNow);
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
     * Records that {@code instance}'s start failed, and returns whether a part of it may still run: whether
     * {@code partsThatMayRun} holds any. With none, the instance ends at once, its record moving from STARTING to
     * STOPPED, as the domain model's "fails" says. Otherwise it's recorded as stopping while those parts are stopped.
     */
    private boolean recordFailedStart(
            final LiveModelInstance instance,
            final List<ModelInstancePart> partsThatMayRun
    ) {
        if (partsThatMayRun.isEmpty()) {
            recordStopped(instance, STARTING);
            log.info("Instance {} has stopped: nothing of it ran", instance.id());
            return false;
        }
        return recordStopping(instance.id());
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
        recordStopped(instance, STOPPING);
        capacity.remove(instance);
    }

    /**
     * Records {@code instance} stopped from state {@code from}, once nothing of it runs on its workers; a failure is
     * left to reconciliation.
     */
    private void recordStopped(final LiveModelInstance instance, final ModelInstanceState from) {
        try {
            if (!moveRecord(instance.id(), from, STOPPED)) {
                log.warn(
                        "Instance {}'s end wasn't recorded: its record isn't {}; "
                                + "reconciliation will settle it",
                        instance.id(),
                        from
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
        attemptOrFail(instance, worker, profile, victims, ExcludedWorkers.NONE, () -> {
            work.run();
            return empty();
        });
    }

    /**
     * Runs a start, or a wait for one, in the background, and returns what it returns. If it fails, it returns
     * nothing, and the instance is stopped ({@link #failModelInstanceStart}). Its lease fails then, or moves if the
     * worker lacked the model's files, leaving out {@code excludedWorkers} too. A broad catch: each instance's start is
     * work of its own.
     */
    private <T> Optional<T> attemptOrFail(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final ExcludedWorkers excludedWorkers,
            final Supplier<Optional<T>> attempt
    ) {
        try {
            return attempt.get();
        } catch (RuntimeException exception) {
            failModelInstanceStart(
                    instance,
                    new PartOnWorker(worker, MAIN),
                    profile,
                    victims,
                    excludedWorkers,
                    exception
            );
            return empty();
        }
    }

    /**
     * A start, or a wait for one, that failed; a split instance ends as a whole (D416). Its end is recorded first, or
     * its stop if a part may still run, then its lease fails, so a lease seen failed never has its instance recorded as
     * starting (#399), then its parts are stopped, MAIN first. A part whose worker refused the start isn't stopped:
     * that worker launched nothing, so an instance with no other part ends at once. A stopped instance's
     * memory stays taken until its workers have let it go: one that doesn't say so in time leaves it stopping, for
     * reconciliation. Its victims are left to reconciliation too. A failure on {@code failedPart}'s
     * worker is logged as a start's failure there. So a worker that refused the start isn't asked again for the
     * profile's parts in that role, until it reports a changed configuration or the server restarts (D424, D426). A
     * failure that names no worker, say a record that can't be written, is logged as it is. A MAIN start refused for
     * want of the model's files moves the lease instead (D425), and so does a split's part refused because its worker's
     * link is down (D429). The move leaves out {@code excludedWorkers}, the workers that the lease's placements have
     * left out so far.
     */
    private void failModelInstanceStart(
            final LiveModelInstance instance,
            final @Nullable PartOnWorker failedPart,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final ExcludedWorkers excludedWorkers,
            final RuntimeException exception
    ) {
        if (failedPart != null
                && failedPart.role() == MAIN
                && exception instanceof ModelFilesMissingException) {
            moveLeaseWithoutRefusingWorker(
                    instance,
                    failedPart,
                    UnmetNeed.MODEL_FILES,
                    excludedWorkers,
                    profile,
                    victims,
                    exception
            );
            return;
        }
        if (failedPart != null && exception instanceof LinkDownException linkDown) {
            // whichever of the answer and a reading DECK asked for last stands, so other leases leave the worker out
            capacity.reportLinkDown(failedPart.worker().id(), linkDown.askedAt());
            moveLeaseWithoutRefusingWorker(
                    instance,
                    failedPart,
                    UnmetNeed.LINK,
                    excludedWorkers,
                    profile,
                    victims,
                    exception
            );
            return;
        }
        if (failedPart == null) {
            log.warn(
                    "Instance {} of {} failed to start: {}",
                    instance.id(),
                    profile.id(),
                    exception.getMessage(),
                    exception
            );
        } else {
            refuseIfTheSameStartWouldFailAgain(failedPart, profile, exception);
            logStartFailure(instance.id(), failedPart, profile, exception);
        }
        final var refusedPart = refusedPart(failedPart, exception);
        final var partsThatMayRun = partsThatMayRun(instance, failedPart, refusedPart);
        final var mayRun = recordFailedStart(instance, partsThatMayRun);
        capacity.failStart(instance, victims, mayRun, now())
                .ifPresent(lease -> log.warn(
                        "Lease {} on {} failed with its instance",
                        lease.id(),
                        profile.id()
                ));
        if (mayRun) {
            stopFailedInstance(instance, partsThatMayRun);
        }
    }

    /**
     * A start that {@code refusedPart}'s worker turned down, after the instance was recorded, for a reason that
     * passes: it lacked {@code unmetNeed}. Either a MAIN part lacked the model's files, though the worker's report had
     * them a moment before (D422). Or the worker's link was down for a split's part (D429). The instance ends, as a
     * whole if split (D416), and the worker isn't refused. Its lease goes to a new instance of the same kind rather
     * than fail (D425).
     * <p>
     * The lease leaves out {@code excludedWorkers}, the workers tried before. It also leaves out the worker that turned
     * the part down, in the parts that {@code unmetNeed} says. So two workers can't pass the lease back and forth.
     * <p>
     * The next instance's start may be refused the same way, and come here again. Each time, one more worker is left
     * out, so the moves end: after at most one per worker, the lease fails.
     */
    private void moveLeaseWithoutRefusingWorker(
            final LiveModelInstance instance,
            final PartOnWorker refusedPart,
            final UnmetNeed unmetNeed,
            final ExcludedWorkers excludedWorkers,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final RuntimeException exception
    ) {
        logStartFailure(instance.id(), refusedPart, profile, exception);
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var excludedWorkersNow = unmetNeed.leaveOut(
                excludedWorkers,
                refusedPart.worker().id()
        );
        // the parts go first, so the memory they held counts for the lease's next instance
        final var partsThatMayRun = partsThatMayRun(instance, refusedPart, refusedPart);
        final var mayRun = recordFailedStart(instance, partsThatMayRun);
        final var partsGone = !mayRun
                || stopPartsLeavingFailuresToReconciliation(instance, partsThatMayRun);
        if (mayRun && partsGone) {
            recordStopped(instance, STOPPING);
            log.info("Instance {} has stopped", instance.id());
        }
        final var relocationResult = capacity.relocateLeaseOfFailedStart(
                instance,
                victims,
                !partsGone,
                profile.id(),
                workerModelName(profile),
                needs,
                excludedWorkersNow,
                now()
        );
        switch (relocationResult) {
            case LeaseEnded() -> log.info(
                    "Instance {} of {} ended with its lease",
                    instance.id(),
                    profile.id()
            );
            case LeaseFailed(var lease) -> log.warn(
                    "Lease {} on {} failed: no new instance of it fits the workers left",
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
                startModelInstance(nextInstance, nextPlacement, profile, excludedWorkersNow);
            }
            case SplitMoved(var lease, var nextInstance, var nextVictims) -> {
                log.info(
                        "Lease {} on {} gets another split, without worker {} {}",
                        lease.id(),
                        profile.id(),
                        refusedPart.worker().name(),
                        unmetNeed.partsLeftOut()
                );
                startSplitInstance(nextInstance, nextVictims, profile, excludedWorkersNow);
            }
        }
    }

    /**
     * Suppose {@code failedPart}'s worker refused the start for a reason the same start would meet again, such as a
     * model that its configuration doesn't name. Then the worker is kept out of {@code profile}'s parts in that part's
     * role (#410, D424). Those parts go to other workers, or the profile is hidden if none is left. The refusal lasts
     * until the worker reports a changed configuration, or until the server restarts (D426). A refusal for missing
     * model files isn't one, since a copy of the files lifts it (D422).
     */
    private void refuseIfTheSameStartWouldFailAgain(
            final PartOnWorker failedPart,
            final ModelProfile profile,
            final RuntimeException exception
    ) {
        if (exception instanceof InferenceServerStartRefusedException) {
            capacity.refuse(failedPart.worker().id(), profile.id(), failedPart.role());
        }
    }

    /**
     * Logs why instance {@code instanceId} of {@code profile} failed to start on {@code failedPart}'s worker. A worker
     * that refused the start, or DECK's key, needs an operator: the same start would fail again. One without the
     * model's files needs them put on it; until then a start there fails the same way. One whose link is down takes no
     * part in a split until its link is up (D429).
     */
    private void logStartFailure(
            final ModelInstanceId instanceId,
            final PartOnWorker failedPart,
            final ModelProfile profile,
            final RuntimeException exception
    ) {
        final var worker = failedPart.worker();
        switch (exception) {
            case InferenceServerStartRefusedException refusal -> log.error(
                    "Worker {} refused to start {} for instance {} of {}: {}. Until the worker reports a changed "
                            + "configuration or DECK restarts, DECK gives {}'s {} parts only to its other workers. "
                            + "To fix it, change the worker's configuration and restart the worker, or replace the "
                            + "profile with a new one and restart DECK",
                    worker.name(),
                    profile.upstreamModelName(),
                    instanceId,
                    profile.id(),
                    refusal.reason(),
                    profile.id(),
                    failedPart.role().getValue(),
                    refusal
            );
            case ModelFilesMissingException missingFiles -> log.warn(
                    "Worker {} doesn't hold the files of {}, so instance {} of {} couldn't start there: {}. "
                            + "Its lease goes to another worker if one can take it, and DECK may place it there "
                            + "again once the files are back",
                    worker.name(),
                    profile.upstreamModelName(),
                    instanceId,
                    profile.id(),
                    missingFiles.reason(),
                    missingFiles
            );
            case LinkDownException linkDown -> log.warn(
                    "Worker {}'s link is down, so instance {} of {} couldn't start its {} part there: {}. Its lease "
                            + "goes to a split without that worker if one fits. A later split's start checks the "
                            + "worker's link again",
                    worker.name(),
                    instanceId,
                    profile.id(),
                    failedPart.role().getValue(),
                    linkDown.reason(),
                    linkDown
            );
            case WorkerKeyRefusedException keyRefusal -> log.error(
                    "Worker {} refused DECK's key, so instance {} of {} couldn't start: "
                            + "check DECK's key file {} for this worker against the worker's key",
                    worker.name(),
                    instanceId,
                    profile.id(),
                    worker.keyFile(),
                    keyRefusal
            );
            default -> log.warn(
                    "Instance {} of {} on worker {} failed to start: {}",
                    instanceId,
                    profile.id(),
                    worker.name(),
                    exception.getMessage(),
                    exception
            );
        }
    }

    /**
     * Stops {@code partsThatMayRun}, MAIN first (D402): the parts of an instance whose start failed that may run. It
     * records the instance's end once every worker has let its part go, which frees its memory. Suppose a worker can't
     * be asked, or doesn't let its part go in time. Then the instance is left stopping, with its memory still taken.
     * Reconciliation asks again, and records its end once it has gone.
     */
    private void stopFailedInstance(
            final LiveModelInstance instance,
            final List<ModelInstancePart> partsThatMayRun
    ) {
        if (stopParts(instance, partsThatMayRun)) {
            recordGone(instance);
            log.info("Instance {} has stopped", instance.id());
            return;
        }
        capacity.finishStart(instance);
    }

    /**
     * {@code failedPart}, if {@code exception} is its worker's refusal of the start (a 400 in worker.yaml). The worker
     * refuses before it launches anything, so nothing of the instance runs there, and it isn't asked to stop it. A 409
     * conflict isn't such a refusal: an instance with that id runs on the worker.
     */
    private static @Nullable PartOnWorker refusedPart(
            final @Nullable PartOnWorker failedPart,
            final RuntimeException exception
    ) {
        return exception instanceof InferenceServerStartRefusedException ? failedPart : null;
    }

    /**
     * Asks the workers of {@code instance}'s {@code parts} to stop them, in order, and waits. True if all let go in
     * time.
     */
    private boolean stopParts(
            final LiveModelInstance instance,
            final List<ModelInstancePart> parts
    ) {
        return parts.stream()
                .map(part -> stopPart(instance, capacity.workerOf(part)))
                .reduce(true, Boolean::logicalAnd);
    }

    /**
     * The parts of {@code instance} that may run after its start failed on {@code failedPart}. Those are the parts that
     * DECK asked to start, but {@code refusedPart}, whose worker turned it down before launching anything. A split's
     * helpers start in order, and its MAIN part last. So DECK asked every helper up to the failed part, and the MAIN
     * part only if it's the failed part. A failure that names no part leaves every part as one that may run. An
     * instance has at most one part on a worker, as the key of its parts' table says, and lists its MAIN part first.
     */
    private static List<ModelInstancePart> partsThatMayRun(
            final LiveModelInstance instance,
            final @Nullable PartOnWorker failedPart,
            final @Nullable PartOnWorker refusedPart
    ) {
        if (failedPart == null) {
            return instance.parts();
        }
        final var failedWorkerId = failedPart.worker().id();
        final var everyHelperWasAsked = failedPart.role() == MAIN;
        final var helpersAskedBefore = instance.parts().stream()
                .filter(part -> part.role() == HELPER)
                .takeWhile(part -> everyHelperWasAsked || !part.workerId().equals(failedWorkerId))
                .map(ModelInstancePart::workerId)
                .collect(toSet());
        final var refusingWorkerId = mapNullable(refusedPart, refused -> refused.worker().id());
        return instance.parts().stream()
                .filter(part -> helpersAskedBefore.contains(part.workerId())
                        || part.workerId().equals(failedWorkerId))
                .filter(part -> !part.workerId().equals(refusingWorkerId))
                .toList();
    }

    /**
     * As {@link #stopParts}, but a failure counts as parts not yet gone, left to reconciliation, so that a lease that
     * waits for the stops is still moved or failed. A broad catch: a failed stop mustn't leave the lease loading.
     */
    private boolean stopPartsLeavingFailuresToReconciliation(
            final LiveModelInstance instance,
            final List<ModelInstancePart> partsThatMayRun
    ) {
        try {
            return stopParts(instance, partsThatMayRun);
        } catch (RuntimeException stopFailure) {
            log.warn(
                    "Instance {} couldn't be stopped; reconciliation will ask again",
                    instance.id(),
                    stopFailure
            );
            return false;
        }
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
