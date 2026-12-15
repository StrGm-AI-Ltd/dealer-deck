package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.Implementation.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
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

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.local.client.model.InferenceServer;
import com.strgmai.deck.local.client.model.InferenceServerStartRequest;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.ModelInstanceStartFailedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.repository.ModelInstanceRepository;
import com.strgmai.deck.repository.ModelProfileRepository;
import com.strgmai.deck.repository.WorkerRepository;
import com.strgmai.deck.service.AbstractDeckServer;
import com.strgmai.deck.service.ChatStream;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * DECK's LOCAL server: it runs its profiles' models on its workers' boards, through each board's worker program.
 * <ul>
 *   <li>A lease uses a free instance of its profile if there is one. Otherwise a new instance goes on the first worker
 *   with enough free memory, or, if none has, on the first where stopping idle instances makes room
 *   ({@link LocalCapacity}).</li>
 *   <li>If no worker can make room that way, the lease is refused. Its blockers are the fewest leases on one worker whose
 *   end would make room, for DEALER to evict; none if ending leases wouldn't make room either.</li>
 *   <li>A lease is LOADING until its instance runs, then READY. If its instance fails to start, or goes, the lease fails
 *   with it, as EVICTED until DECK's API has a failed state (#175).</li>
 *   <li>A new instance is recorded, and committed, before any worker is asked to start it, so its parts are checked
 *   first and DECK finds it again after a restart.</li>
 *   <li>An instance goes on running after its lease ends, for the next lease on its profile.</li>
 *   <li>An instance being stopped keeps its memory until its worker has let it go, as one whose start failed does.</li>
 *   <li>Reconciliation, at startup and on a timer, compares DECK's records with what each worker runs: it stops what
 *   DECK doesn't know, records what has started, failed or gone, fails the leases whose instances have gone, and takes
 *   instances off disabled workers.</li>
 * </ul>
 * The decisions are made under {@link #lock}, from memory; recording and calling workers happen outside it.
 */
@Component
public class LocalServer extends AbstractDeckServer {
    private static final Logger log = LoggerFactory.getLogger(LocalServer.class);

    /**
     * How a lease ends when its instance fails or goes. DECK's v0.5 API has no failed state yet, and DEALER places an
     * evicted lease's session again, which is what the domain model asks for a failed one.
     */
    // TODO(#175): FAILED, once DECK's API has it
    private static final LeaseState FAILED_LEASE = EVICTED;

    private final LocalProperties localProperties;
    private final ModelProfileRepository modelProfileRepository;
    private final WorkerRepository workerRepository;
    private final ModelInstanceRepository modelInstanceRepository;
    private final WorkerPrograms workerPrograms;
    /** The workers and their instances. Guarded by {@link #lock}, as the leases are. */
    private final LocalCapacity capacity = new LocalCapacity();
    /** The profiles already warned about for lacking their engine and memory: DEALER reads the offer every few seconds. */
    private final Set<ModelProfileId> warnedWithoutNeeds = ConcurrentHashMap.newKeySet();
    /** The profiles already warned about for needing more memory than any one worker has. */
    private final Set<ModelProfileId> warnedTooLarge = ConcurrentHashMap.newKeySet();

    public LocalServer(
            final DeckProperties properties,
            final LocalProperties localProperties,
            final ModelProfileRepository modelProfileRepository,
            final WorkerRepository workerRepository,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final ObjectMapper mapper
    ) {
        super(properties, mapper);
        this.localProperties = localProperties;
        this.modelProfileRepository = modelProfileRepository;
        this.workerRepository = workerRepository;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
    }

    /** A profile on offer here can be placed: see {@link #canBePlaced}. */
    @Override
    protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
        return modelProfileRepository.profileOnOffer(profileId, now())
                .filter(this::canBePlaced)
                .orElseThrow(() -> new UnknownProfileException(profileId));
    }

    /**
     * Whether {@code profile} can be placed here: it says which engine it needs and how much memory, and one worker could
     * hold it. One that can't is hidden, with a warning the first time, so an operator learns why it isn't offered. Until
     * reconciliation has found the workers, none is hidden for its size.
     */
    private boolean canBePlaced(final ModelProfile profile) {
        final var needs = profile.localNeeds();
        if (needs == null) {
            if (warnedWithoutNeeds.add(profile.id())) {
                log.warn("Profile {} isn't offered: it doesn't say which engine it needs and how much memory, so no worker can be chosen for it",
                        profile.id());
            }
            return false;
        }
        final boolean workersKnown;
        final boolean fits;
        synchronized (lock) {
            workersKnown = !capacity.workers().isEmpty();
            fits = capacity.fitsOneWorker(needs);
        }
        // TODO(#171): offer a profile that needs several workers, marked as such
        if (workersKnown && !fits && warnedTooLarge.add(profile.id())) {
            log.warn("Profile {} isn't offered: it needs {} bytes of memory with {}, more than any active worker running it has; "
                    + "splitting a model across workers comes with #171", profile.id(), needs.memoryBytes(), needs.engine());
        }
        return fits || !workersKnown;
    }

    private List<OfferedProfile> offeredProfiles() {
        final var profiles = modelProfileRepository.profilesOnOffer(now()).stream()
                .filter(this::canBePlaced)
                .toList();
        synchronized (lock) {
            return profiles.stream()
                    .map(this::offeredProfile)
                    .toList();
        }
    }

    /** {@code profile} as DEALER sees it: loaded while an instance of it runs. Under the lock. */
    // TODO(#171): the free leases, and the mark of a profile that needs several workers
    private OfferedProfile offeredProfile(final ModelProfile profile) {
        return new OfferedProfile(profile.id(), profile.modelName(), null, profile.contextWindow(), null,
                capacity.isLoaded(profile.id()) ? LOADED : UNLOADED,
                mapNullable(profile.loadingTime(), loadingTime -> toIntExact(loadingTime.toMillis())), List.of(), Prices.of(profile.prices()), null,
                activeLeaseIds(profile.id()).size(), List.of());
    }

    @Override
    public OfferedProfiles modelProfiles() {
        return new OfferedProfiles(properties.serverName(), LOCAL, offeredProfiles());
    }

    @Override
    public ServerState state() {
        return new ServerState(properties.serverName(), LOCAL, null, offeredProfiles(), recentLeases(), List.of(), spendUsd());
    }

    @Override
    protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
        final var needs = requireNonNull(profile.localNeeds(), "a profile on offer here has its needs");
        final var freeInstance = capacity.freeInstanceOf(profile.id());
        if (freeInstance.isPresent()) {
            return leaseOnFreeInstance(profile, sessionRef, freeInstance.get());
        }
        final var placement = capacity.placementFor(needs)
                .orElseThrow(() -> new LeaseConflictException("No worker has room for " + profile.id(), capacity.leasesInTheWay(needs)));
        // TODO(#172): a lease waiting for its room is WAITING_FOR_ROOM, not LOADING
        final var lease = registerLease(profile, sessionRef, LOADING);
        final var instance = capacity.reserve(placement, profile.id(), needs.memoryBytes(), lease, now());
        log.info("Lease {} on {} gets a new instance on worker {}, after stopping {} idle ones", lease.id(), profile.id(), placement.worker().name(),
                placement.victims().size());
        Thread.ofVirtual().name("start-" + lease.id()).start(() -> start(instance, placement, profile));
        return lease;
    }

    /** A lease on a free instance: ready at once if it runs, or once its start finishes. Under the lock. */
    private LeaseRecord leaseOnFreeInstance(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LiveModelInstance instance
    ) {
        final var running = instance.state() == RUNNING;
        final var lease = registerLease(profile, sessionRef, running ? READY : LOADING);
        instance.attach(lease);
        if (instance.id() == null) {
            // a new instance gets its id once its start has stopped its victims and recorded its plan
            log.info("Lease {} on {} uses the new instance on worker {}, whose record doesn't exist yet", lease.id(), profile.id(),
                    workerOf(instance).name());
        } else {
            log.info("Lease {} on {} uses instance {}, {}", lease.id(), profile.id(), instance.id(), instance.state());
        }
        if (!running && !instance.isBusy()) {
            // found starting by reconciliation, with nothing waiting for it: wait for it now
            instance.startWork();
            final var worker = workerOf(instance);
            Thread.ofVirtual().name("await-" + lease.id()).start(() -> runOrFail(instance, worker, profile, List.of(),
                    () -> awaitRunning(instance, worker, profile)));
        }
        return lease;
    }

    /** The worker {@code instance}'s MAIN part is on. Under the lock. */
    private Worker workerOf(final LiveModelInstance instance) {
        return capacity.workers().stream()
                .filter(worker -> worker.id().equals(instance.mainWorkerId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Instance " + instance.id() + " is on worker " + instance.mainWorkerId() + ", which DECK doesn't know"));
    }

    /** Makes room, records the new instance, and starts it on its worker: in the background, outside the lock. */
    private void start(
            final LiveModelInstance instance,
            final Placement placement,
            final ModelProfile profile
    ) {
        final var worker = placement.worker();
        runOrFail(instance, worker, profile, placement.victims(), () -> {
            placement.victims().forEach(victim -> stopToMakeRoom(victim, worker));
            final List<ModelInstancePart> parts;
            synchronized (lock) {
                parts = instance.parts();
            }
            final var instanceId = modelInstanceRepository.plan(profile.id(), parts, now()).id();
            synchronized (lock) {
                instance.markPlanned(instanceId);
            }
            modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, STARTING, now());
            synchronized (lock) {
                instance.setState(STARTING);
            }
            log.info("Instance {} of {} is starting on worker {}", instanceId, profile.id(), worker.name());
            startOnWorker(worker, instanceId, startRequest(profile));
            awaitRunning(instance, worker, profile);
        });
    }

    /**
     * What a worker is asked to start for {@code profile}: its whole model, by the name its workers' configuration gives
     * it, which a LOCAL profile keeps as its upstream model name (D403).
     */
    private static InferenceServerStartRequest startRequest(final ModelProfile profile) {
        return new InferenceServerStartRequest(MAIN, new WorkerModelName(profile.upstreamModelName().value()), profile.contextWindow(),
                Share.WHOLE, List.of());
    }

    /** Asks {@code worker} to start the instance, and asks again once if the answer is lost: a start is safe to repeat. */
    private void startOnWorker(
            final Worker worker,
            final ModelInstanceId instanceId,
            final InferenceServerStartRequest startRequest
    ) {
        try {
            workerPrograms.startInferenceServerInstance(worker, instanceId, startRequest);
        } catch (WorkerUnavailableException exception) {
            log.warn("Worker {} didn't confirm the start of instance {}; asking again", worker.name(), instanceId, exception);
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
        final ModelInstanceId instanceId;
        synchronized (lock) {
            instanceId = requireNonNull(instance.id(), "a starting instance has a record");
        }
        final var deadline = now().plus(localProperties.loadTimeout());
        while (!markRunningIfItRuns(instance, instanceId, worker, profile, deadline)) {
            pause(localProperties.readinessInterval());
        }
    }

    /**
     * Asks {@code worker} once how the instance's inference server is doing. Records it running and returns true if it
     * runs; returns false while it starts, or its worker doesn't answer, until {@code deadline}; throws otherwise.
     */
    private boolean markRunningIfItRuns(
            final LiveModelInstance instance,
            final ModelInstanceId instanceId,
            final Worker worker,
            final ModelProfile profile,
            final Instant deadline
    ) {
        final Optional<InferenceServer> inferenceServer;
        try {
            inferenceServer = workerPrograms.inferenceServerInstance(worker, instanceId);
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
                        "worker " + worker.name() + " didn't answer within " + localProperties.loadTimeout()
                );
            }
            return false;
        }
        final var server = inferenceServer.orElseThrow(() -> new ModelInstanceStartFailedException(
                instanceId,
                "worker " + worker.name() + " runs no inference server for it"
        ));
        // an expression, so a state the worker's API adds can't go unhandled
        return switch (server.state()) {
            case RUNNING -> {
                markRunning(
                        instance,
                        instanceId,
                        worker,
                        profile,
                        requireNonNull(
                                server.address(),
                                "a running inference server has an address"
                        )
                );
                yield true;
            }
            case FAILED -> throw new ModelInstanceStartFailedException(
                    instanceId,
                    String.valueOf(server.failure())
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
                yield false;
            }
        };
    }

    private void markRunning(
            final LiveModelInstance instance,
            final ModelInstanceId instanceId,
            final Worker worker,
            final ModelProfile profile,
            final InferenceServerAddress address
    ) {
        modelInstanceRepository.markModelInstanceRunning(instanceId, address);
        synchronized (lock) {
            instance.setState(RUNNING);
            final var lease = instance.lease();
            if (lease != null) {
                markReady(lease);
            }
            instance.finishWork();
        }
        log.info("Instance {} of {} is running on worker {} at {}", instanceId, profile.id(), worker.name(), address);
    }

    /** Stops an idle instance on {@code worker} and waits for its memory to be free. */
    private void stopToMakeRoom(final LiveModelInstance victim, final Worker worker) {
        final var victimId = requireNonNull(victim.id(), "an idle instance has a record");
        recordStopping(victimId);
        log.info("Stopping idle instance {} on worker {} to make room", victimId, worker.name());
        workerPrograms.stopInferenceServerInstance(worker, victimId);
        if (!awaitGone(worker, victimId)) {
            throw new IllegalStateException("Instance " + victimId + " on worker " + worker.name() + " didn't stop within " + localProperties.stopTimeout());
        }
        recordGone(victim, victimId);
        log.info("Instance {} on worker {} has stopped", victimId, worker.name());
    }

    /**
     * Records that an instance's inference server is being stopped, and returns true; or, for one only planned, which no
     * worker was asked to start, forgets it and returns false. A record that can't be written counts as stopping:
     * reconciliation settles it.
     */
    private boolean recordStopping(final ModelInstanceId instanceId) {
        try {
            if (modelInstanceRepository.changeModelInstanceState(instanceId, STARTING, STOPPING, now())
                    || modelInstanceRepository.changeModelInstanceState(instanceId, RUNNING, STOPPING, now())) {
                return true;
            }
            return !modelInstanceRepository.forgetPlannedModelInstance(instanceId);
        } catch (RuntimeException recordFailure) {
            log.error("Instance {}'s stop couldn't be recorded; reconciliation will settle it", instanceId, recordFailure);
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

    /** Records that an instance's inference server has gone, and gives back its memory; a failed record is reconciliation's. */
    private void recordGone(final LiveModelInstance instance, final ModelInstanceId instanceId) {
        try {
            modelInstanceRepository.changeModelInstanceState(instanceId, STOPPING, STOPPED, now());
        } catch (RuntimeException recordFailure) {
            log.error("Instance {}'s end couldn't be recorded; reconciliation will", instanceId, recordFailure);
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
            log.debug("Worker {} didn't say whether instance {} has stopped; asking again", worker.name(), instanceId, exception);
            return false;
        }
    }

    /**
     * Runs a start, or a wait for one, in the background; if it fails, its lease fails and the instance is stopped
     * ({@link #fail}). A broad catch: each instance's start is work of its own.
     */
    private void runOrFail(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final Runnable work
    ) {
        try {
            work.run();
        } catch (RuntimeException exception) {
            fail(instance, worker, profile, victims, exception);
        }
    }

    /**
     * A start, or a wait for one, that failed. Its stop is recorded first, then its lease fails, so a lease seen failed
     * never has its instance recorded as starting (#399). Its memory stays taken until its worker has let it go: one that
     * doesn't say so in time leaves it stopping, for reconciliation. Its victims are left to reconciliation too.
     */
    private void fail(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelProfile profile,
            final List<LiveModelInstance> victims,
            final RuntimeException exception
    ) {
        final @Nullable ModelInstanceId instanceId;
        synchronized (lock) {
            instanceId = instance.id();
        }
        log.warn("An instance of {} on worker {} failed to start: {}", profile.id(), worker.name(), exception.getMessage(), exception);
        // a worker may run it unless it was only planned, and its record forgotten
        final var mayRun = instanceId != null && recordStopping(instanceId);
        final @Nullable LeaseRecord lease;
        synchronized (lock) {
            lease = instance.lease();
            if (lease != null) {
                lease.end(FAILED_LEASE);
                instance.detach(now());
            }
            if (mayRun) {
                instance.setState(STOPPING);
            } else {
                capacity.remove(instance);
            }
            victims.forEach(LiveModelInstance::finishWork);
        }
        if (lease != null) {
            log.warn("Lease {} on {} failed with its instance", lease.id(), profile.id());
        }
        if (mayRun && instanceId != null) {
            stopFailedInstance(instance, worker, instanceId);
        }
    }

    /**
     * Asks {@code worker} to stop a failed instance, and waits for it to be gone, to record its end and give back its
     * memory. If the worker can't be asked, or doesn't let it go in time, the instance is left stopping, with its memory
     * still taken: reconciliation asks again, and records its end once it has gone.
     */
    private void stopFailedInstance(
            final LiveModelInstance instance,
            final Worker worker,
            final ModelInstanceId instanceId
    ) {
        try {
            workerPrograms.stopInferenceServerInstance(worker, instanceId);
            if (awaitGone(worker, instanceId)) {
                recordGone(instance, instanceId);
                log.info("Instance {} on worker {} has stopped", instanceId, worker.name());
                return;
            }
            log.warn("Instance {} on worker {} didn't stop within {}; reconciliation will ask again", instanceId, worker.name(), localProperties.stopTimeout());
        } catch (WorkerUnavailableException stopFailure) {
            log.warn("Worker {} couldn't stop instance {}; reconciliation will ask again", worker.name(), instanceId, stopFailure);
        }
        synchronized (lock) {
            instance.finishWork();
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
            usedInstance = detach(leaseId, at);
        }
        usedInstance.ifPresent(instanceId -> modelInstanceRepository.markModelInstanceUsed(instanceId, at));
    }

    @Override
    public LeaseSnapshot evictLease(final LeaseId leaseId) {
        final var at = now();
        final LeaseSnapshot evicted;
        final Optional<ModelInstanceId> usedInstance;
        synchronized (lock) {
            evicted = super.evictLease(leaseId);
            usedInstance = detach(leaseId, at);
        }
        usedInstance.ifPresent(instanceId -> modelInstanceRepository.markModelInstanceUsed(instanceId, at));
        return evicted;
    }

    /** Frees the instance {@code leaseId} used, if any, and returns its id, to record its last use. Under the lock. */
    private Optional<ModelInstanceId> detach(final LeaseId leaseId, final Instant at) {
        return capacity.instanceLeasedBy(leaseId)
                .flatMap(instance -> {
                    instance.detach(at);
                    return Optional.ofNullable(instance.id());
                });
    }

    // TODO(#160): relay a chat to its lease's instance, in #160's next pull request
    @Override
    public ChatStream openChatStream(
            final LeaseId leaseId,
            final @Nullable String providerAuthorization,
            final ChatRequest chatRequest
    ) {
        throw new UnsupportedOperationException("Chats on the LOCAL server come with #160's next pull request");
    }

    /**
     * Compares DECK's records with what each worker runs, then takes the result as the server's view: at startup, and
     * every {@code deck.local.reconcile-interval-millis}. A worker that can't answer keeps its records as they are.
     */
    @Scheduled(fixedDelayString = "${deck.local.reconcile-interval-millis}")
    public void reconcile() {
        final var workers = workerRepository.workers();
        final var records = modelInstanceRepository.liveModelInstances();
        final var answered = workers.stream()
                .filter(worker -> reconcileWith(worker, records))
                .count();
        // noted before the records are read: what changes after this, the records may not show yet
        final long readAfter;
        synchronized (lock) {
            readAfter = capacity.lastChange();
        }
        final var refreshed = modelInstanceRepository.liveModelInstances();
        final List<LeaseRecord> goneLeases;
        final List<LiveModelInstance> leaving;
        final List<LeaseRecord> endedLeases;
        synchronized (lock) {
            goneLeases = capacity.replace(workers, refreshed, readAfter);
            goneLeases.forEach(lease -> lease.end(FAILED_LEASE));
            leaving = capacity.onDisabledWorkers();
            endedLeases = leaveDisabledWorkers(leaving);
        }
        goneLeases.forEach(lease -> log.warn("Lease {} failed: its instance has gone", lease.id()));
        endedLeases.forEach(lease -> log.warn("Lease {} ended: its instance's worker is disabled", lease.id()));
        leaving.forEach(this::stopOnDisabledWorker);
        log.debug("Reconciled with {} of {} workers: {} live instances", answered, workers.size(), refreshed.size());
    }

    /**
     * Ends the leases of {@code leaving}, the instances on disabled workers, and marks the instances stopping, as the
     * domain model asks of a disabled worker (D277). Under the lock.
     */
    private List<LeaseRecord> leaveDisabledWorkers(final List<LiveModelInstance> leaving) {
        final var at = now();
        final List<LeaseRecord> endedLeases = new ArrayList<>();
        leaving.forEach(instance -> {
            final var lease = instance.lease();
            if (lease != null) {
                // TODO(#160): once chats go through DECK, a lease on a disabled worker ends when its current answers finish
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
        final ModelInstanceId instanceId;
        final Worker worker;
        synchronized (lock) {
            instanceId = requireNonNull(instance.id(), "an instance with nothing under way has a record");
            worker = workerOf(instance);
        }
        log.info("Stopping instance {}: its worker {} is disabled", instanceId, worker.name());
        if (recordStopping(instanceId)) {
            stopAtNextChance(worker, instanceId);
        } else {
            synchronized (lock) {
                capacity.remove(instance);
            }
        }
    }

    /** Reconciles {@code worker}'s inference servers with DECK's records; false if it couldn't answer. */
    private boolean reconcileWith(final Worker worker, final List<ModelInstance> records) {
        final List<InferenceServer> inferenceServers;
        try {
            inferenceServers = workerPrograms.inferenceServerInstances(worker);
        } catch (WorkerUnavailableException exception) {
            log.warn("Worker {} couldn't be reconciled: {}", worker.name(), exception.getMessage(), exception);
            return false;
        }
        // read after the worker answered: an instance it lists that a start has just recorded is busy by now
        final Set<ModelInstanceId> busyIds;
        synchronized (lock) {
            busyIds = capacity.busyIds();
        }
        final Map<ModelInstanceId, ModelInstance> recordsOnWorker = records.stream()
                .filter(record -> record.parts().stream().anyMatch(part -> part.workerId().equals(worker.id())))
                .collect(Collectors.toMap(ModelInstance::id, Function.identity()));
        inferenceServers.stream()
                .filter(inferenceServer -> !busyIds.contains(inferenceServer.instanceId()))
                .forEach(inferenceServer -> settle(worker, inferenceServer, recordsOnWorker.get(inferenceServer.instanceId())));
        final var listedIds = inferenceServers.stream()
                .map(InferenceServer::instanceId)
                .collect(Collectors.toSet());
        recordsOnWorker.values().stream()
                .filter(record -> !listedIds.contains(record.id()) && !busyIds.contains(record.id()))
                .forEach(record -> {
                    log.warn("Instance {} has gone from worker {}", record.id(), worker.name());
                    recordEnd(record);
                });
        return true;
    }

    /** Brings a record in line with the inference server {@code worker} runs for it, or stops one DECK doesn't know. */
    private void settle(
            final Worker worker,
            final InferenceServer inferenceServer,
            final @Nullable ModelInstance record
    ) {
        final var instanceId = inferenceServer.instanceId();
        if (record == null) {
            // recorded since this reconciliation read the records, then started and finished: not unknown
            if (modelInstanceRepository.modelInstance(instanceId).filter(fresh -> fresh.state() != STOPPED).isPresent()) {
                return;
            }
            log.info("Stopping inference server {} on worker {}: DECK has no record of it", instanceId, worker.name());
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
        switch (inferenceServer.state()) {
            case FAILED -> {
                log.warn("Instance {} failed on worker {}: {}", instanceId, worker.name(), inferenceServer.failure());
                recordEnd(record);
                // the worker lists a failed instance until it's stopped
                stopAtNextChance(worker, instanceId);
            }
            case RUNNING -> {
                if (record.state() != RUNNING) {
                    modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, STARTING, now());
                    modelInstanceRepository.markModelInstanceRunning(instanceId, requireNonNull(inferenceServer.address(), "a running inference server has an address"));
                    log.info("Instance {} is running on worker {} at {}", instanceId, worker.name(), inferenceServer.address());
                }
            }
            case STARTING -> modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, STARTING, now());
            case STOPPING -> log.debug("Instance {} is stopping on worker {}", instanceId, worker.name());
        }
    }

    /** Records that an instance has ended: a planned one is forgotten, any other is stopped. */
    private void recordEnd(final ModelInstance record) {
        if (record.state() == PLANNED) {
            modelInstanceRepository.forgetPlannedModelInstance(record.id());
        } else {
            modelInstanceRepository.changeModelInstanceState(record.id(), record.state(), STOPPED, now());
        }
    }

    /** Asks {@code worker} to stop an inference server; if it can't, the next reconciliation asks again. */
    private void stopAtNextChance(final Worker worker, final ModelInstanceId instanceId) {
        try {
            workerPrograms.stopInferenceServerInstance(worker, instanceId);
        } catch (WorkerUnavailableException exception) {
            log.warn("Worker {} couldn't stop inference server {}; the next reconciliation will ask again", worker.name(), instanceId, exception);
        }
    }
}
