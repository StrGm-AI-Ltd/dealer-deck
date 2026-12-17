package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.Implementation.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.local.service.InferenceServerChats.inferenceServerLabel;
import static com.strgmai.deck.local.service.InstanceOperation.WAIT_FOR_START;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.lang.Math.toIntExact;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.LeaseNotReadyException;
import com.strgmai.deck.exception.UnknownProfileException;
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
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.service.WorkerRepository;
import com.strgmai.deck.service.AbstractDeckServer;
import com.strgmai.deck.service.ChatStream;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * DECK's LOCAL server: it runs its profiles' models on its workers' boards, through each board's worker program.
 * <ul>
 *   <li>A lease uses a free instance of its profile if there is one: the one its session used last while it ran, or else
 *   a running one before one still loading, then the one unused longest. Otherwise a new instance goes on a worker with
 *   enough free memory before one where stopping idle instances makes room, each by the fewest instances, then the most
 *   free memory (D412, {@link LocalCapacity}). A worker's free memory is no more than its last reading of its real free
 *   memory, taken at each reconciliation and once an instance runs; a worker with no reading gets nothing.</li>
 *   <li>A worker takes one start at a time ({@link StartTurns}): in its turn, a start checks its part against a fresh
 *   reading, crediting what stopping its victims frees. A worker that falls short, or gives no reading, isn't used for
 *   that lease, which goes to another worker, and fails only when none is left (D408, D411).</li>
 *   <li>If no worker can make room that way, the lease is refused. Its blockers are the fewest leases on one worker whose
 *   end would make room, for DEALER to evict; none if ending leases wouldn't make room either.</li>
 *   <li>A lease is LOADING until its instance runs, then READY. If its instance fails to start, or goes, the lease fails
 *   with it, as EVICTED until DECK's API has a failed state (#175).</li>
 *   <li>A new instance is recorded, and committed, before any worker is asked to start it, so its parts are checked
 *   first and DECK finds it again after a restart.</li>
 *   <li>An instance goes on running after its lease ends, for the next lease on its profile.</li>
 *   <li>An instance being stopped keeps its memory until its worker has let it go, as one whose start failed does.</li>
 *   <li>Reconciliation, at startup before the server serves and then on a timer, compares DECK's records with what each
 *   worker runs: it stops what DECK doesn't know, records what has started, failed or gone, fails the leases whose
 *   instances have gone, and takes instances off disabled workers.</li>
 * </ul>
 * The decisions are made under {@link #lock}, from memory; recording and calling workers happen outside it.
 */
@Component
public class LocalServer extends AbstractDeckServer implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(LocalServer.class);

    /**
     * How a lease ends when its instance fails or goes. DECK's v0.5 API has no failed state yet, and DEALER places an
     * evicted lease's session again, which is what the domain model asks for a failed one.
     */
    // TODO(#175): FAILED, once DECK's API has it
    private static final LeaseState FAILED_LEASE_STATE = EVICTED;

    private final LocalProperties localProperties;
    private final ModelProfileRepository modelProfileRepository;
    private final WorkerRepository workerRepository;
    private final ModelInstanceRepository modelInstanceRepository;
    private final WorkerPrograms workerPrograms;
    private final InferenceServerChats inferenceServerChats;
    /** The workers and their instances. Guarded by {@link #lock}, as the leases are. */
    private final LocalCapacity capacity = new LocalCapacity();
    /** The profiles already warned about for lacking their engine and memory: DEALER reads the offer every few seconds. */
    private final Set<ModelProfileId> profilesWarnedWithoutNeeds = ConcurrentHashMap.newKeySet();
    /** The profiles already warned about for needing more memory than any one worker has. */
    private final Set<ModelProfileId> profilesWarnedTooLarge = ConcurrentHashMap.newKeySet();
    /** The workers that didn't answer at their last reconciliation, so each move between answering and not is logged once. */
    private final Set<WorkerId> unansweringWorkers = ConcurrentHashMap.newKeySet();
    /** The workers already warned about for running no engine: reconciliation reads them every interval. */
    private final Set<WorkerId> workersWarnedWithoutEngine = ConcurrentHashMap.newKeySet();
    /** The workers whose last reading of their free memory failed, so each move between giving one and not is logged once. */
    private final Set<WorkerId> workersWithoutReading = ConcurrentHashMap.newKeySet();
    /** One start at a time on each worker (D411). */
    private final StartTurns startTurns = new StartTurns();

    public LocalServer(
            final DeckProperties properties,
            final LocalProperties localProperties,
            final ModelProfileRepository modelProfileRepository,
            final WorkerRepository workerRepository,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final InferenceServerChats inferenceServerChats,
            final ObjectMapper mapper
    ) {
        super(properties, mapper);
        this.localProperties = localProperties;
        this.modelProfileRepository = modelProfileRepository;
        this.workerRepository = workerRepository;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
        this.inferenceServerChats = inferenceServerChats;
    }

    /** A profile on offer here can be placed: see {@link #canBePlaced}. */
    @Override
    protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
        final var profile = modelProfileRepository.profileOnOffer(profileId, now());
        profile.ifPresent(this::warnIfItCantBePlaced);
        return profile.filter(this::canBePlaced)
                .orElseThrow(() -> new UnknownProfileException(profileId));
    }

    /**
     * Whether {@code profile} can be placed here: it says which engine it needs and how much memory, and one worker that
     * hasn't refused to start it could hold it. One that can't is hidden. Until reconciliation has found the workers, none
     * is hidden.
     */
    // TODO(#171): offer a profile that needs several workers, which part 2 splits
    // TODO(#433): marked as needing several workers
    private boolean canBePlaced(final ModelProfile profile) {
        final var needs = profile.localNeeds();
        if (needs == null) {
            return false;
        }
        synchronized (lock) {
            return capacity.workers().isEmpty() || capacity.hasCandidateFor(profile.id(), needs);
        }
    }

    /** Whether one worker could hold an instance needing {@code needs}, by its size alone; any could until they're found. */
    private boolean fitsSomeWorker(final LocalProfileNeeds needs) {
        synchronized (lock) {
            return capacity.workers().isEmpty() || capacity.fitsOneWorker(needs);
        }
    }

    /**
     * Warns about a profile that can't be placed, the first time, so an operator learns why it isn't offered. One hidden
     * because the workers that could hold it refused to start it was logged when they refused.
     */
    private void warnIfItCantBePlaced(final ModelProfile profile) {
        final var needs = profile.localNeeds();
        if (needs == null) {
            if (profilesWarnedWithoutNeeds.add(profile.id())) {
                log.warn(
                        "Profile {} isn't offered: it doesn't say which engine it needs "
                                + "and how much memory, so no worker can be chosen for it",
                        profile.id()
                );
            }
        } else if (!fitsSomeWorker(needs) && profilesWarnedTooLarge.add(profile.id())) {
            log.warn(
                    "Profile {} isn't offered: it needs {} bytes of memory with {}, "
                            + "more than any active worker running it has; "
                            + "splitting a model across workers comes with #171",
                    profile.id(),
                    needs.memoryBytes(),
                    needs.engine()
            );
        }
    }

    private List<OfferedProfile> offeredProfiles() {
        final var profilesOnOffer = modelProfileRepository.profilesOnOffer(now());
        profilesOnOffer.forEach(this::warnIfItCantBePlaced);
        final var placeableProfiles = profilesOnOffer.stream()
                .filter(this::canBePlaced)
                .toList();
        synchronized (lock) {
            return placeableProfiles.stream()
                    .map(this::offeredProfile)
                    .toList();
        }
    }

    /** {@code profile} as DEALER sees it: loaded while an instance of it runs. Under the lock. */
    // TODO(#433): the free leases, and the mark of a profile that needs several workers
    private OfferedProfile offeredProfile(final ModelProfile profile) {
        return new OfferedProfile(
                profile.id(),
                profile.modelName(),
                null,
                profile.contextWindow(),
                null,
                capacity.isLoaded(profile.id()) ? LOADED : UNLOADED,
                mapNullable(
                        profile.loadingTime(),
                        loadingTime -> toIntExact(loadingTime.toMillis())
                ),
                List.of(),
                Prices.of(profile.prices()),
                null,
                activeLeaseIds(profile.id()).size(),
                List.of()
        );
    }

    @Override
    public OfferedProfiles modelProfiles() {
        return new OfferedProfiles(properties.serverName(), LOCAL, offeredProfiles());
    }

    @Override
    public ServerState state() {
        return new ServerState(
                properties.serverName(),
                LOCAL,
                null,
                offeredProfiles(),
                recentLeases(),
                List.of(),
                spendUsd()
        );
    }

    @Override
    protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var freeInstance = capacity.freeInstanceOf(profile.id(), sessionRef);
        if (freeInstance.isPresent()) {
            return leaseOnFreeInstance(profile, sessionRef, freeInstance.get());
        }
        final var placement = capacity.placementFor(profile.id(), needs)
                .orElseThrow(() -> refusal(profile, sessionRef, needs));
        // TODO(#172): a lease waiting for its room is WAITING_FOR_ROOM, not LOADING
        final var lease = registerLease(profile, sessionRef, LOADING);
        final var instance = capacity.reserve(
                placement,
                profile.id(),
                needs.memoryBytes(),
                lease,
                now()
        );
        log.info(
                "Lease {} on {} gets a new instance on worker {}, which first stops {} idle ones",
                lease.id(),
                profile.id(),
                placement.worker().name(),
                placement.victims().size()
        );
        Thread.ofVirtual()
                .name("start-" + lease.id())
                .start(() -> startModelInstance(instance, placement, profile, Set.of()));
        return lease;
    }

    /**
     * The refusal of a lease on {@code profile} that no worker has room for, naming the leases whose end would make room,
     * and logged, since an operator may ask why. Under the lock.
     */
    private LeaseConflictException refusal(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LocalProfileNeeds needs
    ) {
        final var blockers = capacity.leasesInTheWay(profile.id(), needs);
        log.info(
                "Lease on {} for {} refused: no worker has room for {} bytes with {}; "
                        + "the leases whose end would make room: {}",
                profile.id(),
                sessionRef,
                needs.memoryBytes(),
                needs.engine(),
                blockers
        );
        return new LeaseConflictException("No worker has room for " + profile.id(), blockers);
    }

    /** A lease on a free instance: ready at once if it runs, or once its start finishes. Under the lock. */
    private LeaseRecord leaseOnFreeInstance(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LiveModelInstance instance
    ) {
        final var running = instance.state() == RUNNING;
        final var lease = registerLease(profile, sessionRef, running ? READY : LOADING);
        final var lastUsedBySession = instance.wasLastUsedBy(sessionRef);
        instance.attach(lease);
        log.info(
                "Lease {} on {} uses instance {}, {}{}",
                lease.id(),
                profile.id(),
                instance.id(),
                instance.state(),
                lastUsedBySession ? ", which its session used last" : ""
        );
        if (!running && !instance.hasOperationUnderWay()) {
            // found starting by reconciliation, with nothing waiting for it: wait for it now
            instance.begin(WAIT_FOR_START);
            final var worker = capacity.mainWorkerOf(instance);
            Thread.ofVirtual()
                    .name("await-" + lease.id())
                    .start(
                            () -> runOrFail(instance, worker, profile, List.of(), () -> awaitRunning(instance, worker, profile))
                    );
        }
        return lease;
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
        readFreeMemory(worker);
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
            return Optional.empty();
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
        final var freeMemory = readFreeMemory(worker);
        if (freeMemory.isEmpty()) {
            return Optional.of("worker " + worker.name() + " gave no reading of its free memory");
        }
        final long neededMemory = instance.memoryOn(worker.id());
        final long memoryToFree = victims.stream()
                .mapToLong(victim -> victim.memoryOn(worker.id()))
                .sum();
        if (freeMemory.get().value() + memoryToFree >= neededMemory) {
            return Optional.empty();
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
     * Reads {@code worker}'s real free memory into the server's view, and returns it (D408). A worker that gives no
     * reading is forgotten, so it gets nothing placed on it until it gives one (D411); that, and its return, are logged
     * once each way.
     */
    private Optional<FreeMemoryBytes> readFreeMemory(final Worker worker) {
        try {
            final var freeMemory = workerPrograms.freeMemory(worker);
            synchronized (lock) {
                capacity.reportFreeMemory(worker.id(), freeMemory);
            }
            if (workersWithoutReading.remove(worker.id())) {
                log.info("Worker {} gives a reading of its free memory again", worker.name());
            }
            log.debug("Worker {} has {} bytes free", worker.name(), freeMemory);
            return Optional.of(freeMemory);
        } catch (WorkerUnavailableException exception) {
            synchronized (lock) {
                capacity.forgetFreeMemory(worker.id());
            }
            if (workersWithoutReading.add(worker.id())) {
                log.warn(
                        "Worker {} gives no reading of its free memory, "
                                + "so DECK starts nothing there until it does: {}",
                        worker.name(),
                        exception.getMessage(),
                        exception
                );
            } else {
                log.debug("Worker {} still gives no reading of its free memory", worker.name());
            }
            return Optional.empty();
        }
    }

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
                markReady(lease);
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
            return Optional.empty();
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
            return Optional.empty();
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

    /** Waits {@code duration}; an interrupt ends the work it's part of, with the interrupt restored. */
    private static void pause(final Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting", exception);
        }
    }

    @Override
    public void releaseLease(final LeaseId leaseId) {
        final var at = now();
        final Optional<ModelInstanceId> usedInstance;
        synchronized (lock) {
            super.releaseLease(leaseId);
            usedInstance = detachInstanceLeasedBy(leaseId, at);
        }
        usedInstance.ifPresent(
                instanceId -> modelInstanceRepository.markModelInstanceUsed(instanceId, at)
        );
    }

    @Override
    public LeaseSnapshot evictLease(final LeaseId leaseId) {
        final var at = now();
        final LeaseSnapshot evicted;
        final Optional<ModelInstanceId> usedInstance;
        synchronized (lock) {
            evicted = super.evictLease(leaseId);
            usedInstance = detachInstanceLeasedBy(leaseId, at);
        }
        usedInstance.ifPresent(
                instanceId -> modelInstanceRepository.markModelInstanceUsed(instanceId, at)
        );
        return evicted;
    }

    /** Frees the instance {@code leaseId} used, if any, and returns its id, to record its last use. Under the lock. */
    private Optional<ModelInstanceId> detachInstanceLeasedBy(
            final LeaseId leaseId,
            final Instant at
    ) {
        final var usedInstance = capacity.instanceLeasedBy(leaseId);
        usedInstance.ifPresent(instance -> instance.detach(at));
        return usedInstance.map(LiveModelInstance::id);
    }

    /**
     * Relays a chat on lease {@code leaseId} to its instance's inference server, with the key its worker's configuration
     * gives the profile's engine; DEALER's provider credential isn't used. A lease still loading waits for its instance to
     * run, up to the load timeout, as the stub's does: one that ends meanwhile is a {@link LeaseInactiveException}, and one
     * whose instance doesn't run in time a {@link LeaseNotReadyException}.
     */
    @Override
    public ChatStream openChatStream(
            final LeaseId leaseId,
            final @Nullable String providerAuthorization,
            final ChatRequest chatRequest
    ) {
        final var deadline = now().plus(localProperties.loadTimeout());
        Optional<ChatTarget> foundChatTarget;
        do {
            foundChatTarget = chatTargetOf(leaseId);
        } while (foundChatTarget.isEmpty() && pausedBefore(deadline));
        final var chatTarget = foundChatTarget.orElseThrow(() -> new LeaseNotReadyException(
                leaseId,
                localProperties.loadTimeout(),
                localProperties.readinessInterval()
        ));
        return relayCompletion(
                chatTarget.leaseRecord(),
                chatRequest,
                inferenceServerLabel(chatTarget.workerName()),
                inferenceServerChats.openChatStream(
                        chatTarget.instanceId(),
                        chatTarget.workerName(),
                        chatTarget.address(),
                        chatTarget.keyFile(),
                        chatTarget.leaseRecord().profile(),
                        chatRequest
                )
        );
    }

    /**
     * Waits a readiness interval before a chat's next look for its lease's instance, unless {@code deadline} has passed:
     * whether to look again.
     */
    private boolean pausedBefore(final Instant deadline) {
        if (now().isAfter(deadline)) {
            return false;
        }
        pause(localProperties.readinessInterval());
        return true;
    }

    /** Where a chat on lease {@code leaseId} goes once its instance runs; none while it loads. Throws once it has ended. */
    private Optional<ChatTarget> chatTargetOf(final LeaseId leaseId) {
        synchronized (lock) {
            final var leaseRecord = activeLeaseRecord(leaseId);
            return capacity.instanceLeasedBy(leaseId)
                    .filter(instance -> instance.state() == RUNNING)
                    .flatMap(instance -> Optional.ofNullable(instance.address())
                            .map(address -> chatTarget(leaseRecord, instance, address)));
        }
    }

    /** Where a chat on {@code leaseRecord}, on {@code instance}, goes: its address, and its engine's key file. Under the lock. */
    private ChatTarget chatTarget(
            final LeaseRecord leaseRecord,
            final LiveModelInstance instance,
            final InferenceServerAddress address
    ) {
        final var worker = capacity.mainWorkerOf(instance);
        final var needs = requireNonNull(
                leaseRecord.profile().localNeeds(),
                "a lease here is on a LOCAL profile"
        );
        final var keyFile = requireNonNull(
                worker.inferenceKeyFiles().get(needs.engine()),
                "its worker runs its engine"
        );
        return new ChatTarget(leaseRecord, instance.id(), worker.name(), address, keyFile);
    }

    /** Where a lease's chat goes: its instance's inference server, on its worker, and the key file for its engine. */
    private record ChatTarget(
            LeaseRecord leaseRecord,
            ModelInstanceId instanceId,
            WorkerName workerName,
            InferenceServerAddress address,
            Path keyFile
    ) {}

    /**
     * The first reconciliation, before the server serves: until it has run, the server knows no workers, so it would
     * refuse every lease and offer every profile as unloaded (#408). Spring calls this once every singleton exists, before
     * it starts the web server, so a worker that doesn't answer delays the start by the worker's timeouts.
     */
    @Override
    public void afterSingletonsInstantiated() {
        final var reconciliation = reconcileWithWorkers();
        log.info(
                "Reconciled with {} of {} workers before serving: {} live instances",
                reconciliation.answeredWorkers(),
                reconciliation.workers(),
                reconciliation.liveInstances()
        );
    }

    /**
     * Compares DECK's records with what each worker runs, then takes the result as the server's view: every
     * {@code deck.local.reconcile-interval}, after the first reconciliation at startup. A worker that can't answer keeps
     * its records as they are.
     */
    @Scheduled(
            initialDelayString = "${deck.local.reconcile-interval}",
            fixedDelayString = "${deck.local.reconcile-interval}"
    )
    public void reconcile() {
        final var reconciliation = reconcileWithWorkers();
        log.debug(
                "Reconciled with {} of {} workers: {} live instances",
                reconciliation.answeredWorkers(),
                reconciliation.workers(),
                reconciliation.liveInstances()
        );
    }

    /** What a reconciliation found: how many workers answered, of how many, and how many live instances there are. */
    private record Reconciliation(int answeredWorkers, int workers, int liveInstances) {}

    private Reconciliation reconcileWithWorkers() {
        final var workers = workerRepository.workers();
        workers.stream()
                .filter(worker -> worker.inferenceKeyFiles().isEmpty())
                .forEach(this::warnOnceOfNoEngine);
        final var records = modelInstanceRepository.liveModelInstances();
        final var answeredWorkers = new AtomicInteger();
        workers.forEach(worker -> {
            if (reconcileWith(worker, records)) {
                answeredWorkers.incrementAndGet();
            }
        });
        // under the lock, since other threads number their changes as this runs; noted before the records are read, so
        // refreshFrom leaves alone what changes after it, which the records may not show yet
        final long readAfter;
        synchronized (lock) {
            readAfter = capacity.lastChange();
        }
        final var refreshedRecords = modelInstanceRepository.liveModelInstances();
        final List<LeaseRecord> goneLeases;
        final List<LiveModelInstance> leavingInstances;
        final List<LeaseRecord> endedLeases;
        synchronized (lock) {
            goneLeases = capacity.refreshFrom(workers, refreshedRecords, readAfter);
            goneLeases.forEach(lease -> lease.end(FAILED_LEASE_STATE));
            leavingInstances = capacity.onDisabledWorkers();
            endedLeases = leaveDisabledWorkers(leavingInstances);
        }
        goneLeases.forEach(lease -> log.warn("Lease {} failed: its instance has gone", lease.id()));
        endedLeases.forEach(
                lease -> log.warn("Lease {} ended: its instance's worker is disabled", lease.id())
        );
        leavingInstances.forEach(this::stopOnDisabledWorker);
        return new Reconciliation(answeredWorkers.get(), workers.size(), refreshedRecords.size());
    }

    /** Warns, the first time, of a worker that runs no engine, which is never used: an operator learns why (#414). */
    private void warnOnceOfNoEngine(final Worker worker) {
        if (workersWarnedWithoutEngine.add(worker.id())) {
            log.warn(
                    "Worker {} runs no engine, so DECK places no instance on it: "
                            + "add its engines to worker_engine with a deployment migration",
                    worker.name()
            );
        }
    }

    /**
     * Ends the leases of {@code leavingInstances}, the instances on disabled workers, and marks the instances stopping, as the
     * domain model asks of a disabled worker (D277). Under the lock.
     */
    private List<LeaseRecord> leaveDisabledWorkers(final List<LiveModelInstance> leavingInstances) {
        final var at = now();
        final List<LeaseRecord> endedLeases = new ArrayList<>();
        leavingInstances.forEach(instance -> {
            final var lease = instance.lease();
            if (lease != null) {
                // TODO(#424): a lease on a disabled worker ends once its chats under way have finished
                lease.end(EVICTED);
                instance.detach(at);
                endedLeases.add(lease);
            }
            instance.setState(STOPPING);
        });
        return endedLeases;
    }

    /** Stops an instance on a disabled worker: reconciliation records its end once the worker has let it go. */
    private void stopOnDisabledWorker(final LiveModelInstance instance) {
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

    /**
     * Reconciles {@code worker}'s inference servers with DECK's records; false if it couldn't answer. A worker that stops
     * answering is logged once, with the reason, and once again when it answers, never at every reconciliation.
     */
    private boolean reconcileWith(final Worker worker, final List<ModelInstance> records) {
        final List<InferenceServer> inferenceServers;
        try {
            inferenceServers = workerPrograms.inferenceServerInstances(worker);
        } catch (WorkerUnavailableException exception) {
            synchronized (lock) {
                capacity.forgetFreeMemory(worker.id());
            }
            if (unansweringWorkers.add(worker.id())) {
                log.warn(
                        "Worker {} doesn't answer, so its records stay as they are until it does: {}",
                        worker.name(),
                        exception.getMessage(),
                        exception
                );
            } else {
                log.debug("Worker {} still doesn't answer: {}", worker.name(), exception.getMessage());
            }
            return false;
        }
        if (unansweringWorkers.remove(worker.id())) {
            log.info("Worker {} answers again", worker.name());
        }
        readFreeMemory(worker);
        // under the lock, since other threads add, remove and finish instances as this runs; read after the worker answered:
        // an instance it lists that a start has just recorded has that start under way by now
        final Set<ModelInstanceId> idsWithOperationUnderWay;
        synchronized (lock) {
            idsWithOperationUnderWay = capacity.idsWithOperationUnderWay();
        }
        final Map<ModelInstanceId, ModelInstance> recordsOnWorker = records.stream()
                .filter(record -> record.parts().stream().anyMatch(part -> part.workerId().equals(worker.id())))
                .collect(toMap(ModelInstance::id, Function.identity()));
        inferenceServers.stream()
                .filter(inferenceServer -> !idsWithOperationUnderWay.contains(inferenceServer.instanceId()))
                .forEach(inferenceServer -> settleOrLeaveForNextTime(
                        worker,
                        inferenceServer,
                        recordsOnWorker.get(inferenceServer.instanceId())
                ));
        final var listedIds = inferenceServers.stream()
                .map(InferenceServer::instanceId)
                .collect(toSet());
        recordsOnWorker.values().stream()
                .filter(record -> !listedIds.contains(record.id()) && !idsWithOperationUnderWay.contains(record.id()))
                .forEach(record -> recordGoneFrom(worker, record));
        return true;
    }

    /**
     * Settles one inference server. One that can't be settled, say one reported outside worker.yaml or a record that
     * can't be written, is logged and left for the next reconciliation, so the others and the refresh still go on (#409).
     * A broad catch: each inference server's settling is work of its own.
     */
    private void settleOrLeaveForNextTime(
            final Worker worker,
            final InferenceServer inferenceServer,
            final @Nullable ModelInstance record
    ) {
        try {
            settleInferenceServer(worker, inferenceServer, record);
        } catch (RuntimeException exception) {
            log.warn(
                    "Inference server {} on worker {} couldn't be settled; the next reconciliation tries again: {}",
                    inferenceServer.instanceId(),
                    worker.name(),
                    exception.getMessage(),
                    exception
            );
        }
    }

    /**
     * Records the end of an instance {@code worker} no longer runs. One whose end can't be recorded is left for the next
     * reconciliation, as {@link #settleOrLeaveForNextTime} leaves an inference server.
     */
    private void recordGoneFrom(final Worker worker, final ModelInstance record) {
        log.warn("Instance {} has gone from worker {}", record.id(), worker.name());
        try {
            recordEnd(record);
        } catch (RuntimeException exception) {
            log.warn(
                    "Instance {}'s end couldn't be recorded; the next reconciliation tries again",
                    record.id(),
                    exception
            );
        }
    }

    /** Brings a record in line with the inference server {@code worker} runs for it, or stops one DECK doesn't know. */
    private void settleInferenceServer(
            final Worker worker,
            final InferenceServer inferenceServer,
            final @Nullable ModelInstance record
    ) {
        final var instanceId = inferenceServer.instanceId();
        if (record == null) {
            // recorded since this reconciliation read the records, then started and finished: not unknown
            final var recordedSince = modelInstanceRepository.modelInstance(instanceId)
                    .filter(freshRecord -> freshRecord.state() != STOPPED);
            if (recordedSince.isPresent()) {
                return;
            }
            log.info(
                    "Stopping inference server {} on worker {}: DECK has no record of it",
                    instanceId,
                    worker.name()
            );
            stopAtNextChance(worker, instanceId);
            return;
        }
        if (record.state() == STOPPING) {
            // DECK is stopping it: ask again until the worker lets it go, and its end is recorded once it has gone
            if (inferenceServer.state() != InstanceState.STOPPING) {
                stopAtNextChance(worker, instanceId);
            }
            return;
        }
        // case null makes the compiler check that every state is handled: one the worker's API adds can't go unhandled
        switch (inferenceServer.state()) {
            case null -> throw new IllegalStateException(
                    "Worker " + worker.name() + " gave no state for inference server " + instanceId
            );
            case FAILED -> {
                log.warn(
                        "Instance {} failed on worker {}: {}",
                        instanceId,
                        worker.name(),
                        inferenceServer.failure()
                );
                recordEnd(record);
                // the worker lists a failed instance until it's stopped
                stopAtNextChance(worker, instanceId);
            }
            case RUNNING -> {
                if (record.state() != RUNNING) {
                    recordStarted(record);
                    recordRunning(worker, inferenceServer);
                }
            }
            case STARTING -> recordStarted(record);
            case STOPPING -> log.debug("Instance {} is stopping on worker {}", instanceId, worker.name());
        }
    }

    /** Records that a worker has started a PLANNED instance; one already STARTING needs nothing. */
    private void recordStarted(final ModelInstance record) {
        if (record.state() == PLANNED && !moveRecord(record.id(), PLANNED, STARTING)) {
            log.warn(
                    "Instance {}'s start wasn't recorded: "
                            + "its record changed since reconciliation read it",
                    record.id()
            );
        }
    }

    /** Records that {@code worker} runs {@code inferenceServer}, once it has been recorded as STARTING. */
    private void recordRunning(final Worker worker, final InferenceServer inferenceServer) {
        final var instanceId = inferenceServer.instanceId();
        final var address = requireNonNull(
                inferenceServer.address(),
                "a running inference server has an address"
        );
        if (modelInstanceRepository.markModelInstanceRunning(instanceId, address)) {
            log.info(
                    "Instance {} is running on worker {} at {}",
                    instanceId,
                    worker.name(),
                    address
            );
        } else {
            log.warn(
                    "Instance {} runs on worker {}, but its record changed "
                            + "since reconciliation read it; "
                            + "the next reconciliation will settle it",
                    instanceId,
                    worker.name()
            );
        }
    }

    /** Records that an instance has ended: a planned one is forgotten, any other is stopped. */
    private void recordEnd(final ModelInstance record) {
        final var recorded = record.state() == PLANNED
                ? modelInstanceRepository.forgetPlannedModelInstance(record.id())
                : moveRecord(record.id(), record.state(), STOPPED);
        if (!recorded) {
            log.warn(
                    "Instance {}'s end wasn't recorded: "
                            + "its record changed since reconciliation read it",
                    record.id()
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

    /** Asks {@code worker} to stop an inference server; if it can't, the next reconciliation asks again. */
    private void stopAtNextChance(final Worker worker, final ModelInstanceId instanceId) {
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
}
