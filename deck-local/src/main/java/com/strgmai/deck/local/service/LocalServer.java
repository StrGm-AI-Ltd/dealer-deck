package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.Implementation.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.local.service.InferenceServerChats.inferenceServerLabel;
import static com.strgmai.deck.local.service.ModelInstanceLifecycle.pause;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.util.Nulls.mapNullable;
import static java.lang.Math.toIntExact;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;

import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.LeaseNotReadyException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.service.WorkerRepository;
import com.strgmai.deck.service.AbstractDeckServer;
import com.strgmai.deck.service.ChatStream;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * DECK's LOCAL server: it runs its profiles' models on its workers' boards, through each board's worker program. It offers
 * its profiles, grants and ends leases, and relays their chats; {@link ModelInstanceLifecycle} starts and stops the
 * instances, and {@link Reconciler} keeps DECK's records in line with the workers.
 * <ul>
 *   <li>A lease uses a free instance of its profile if there is one: the one its session used last while it ran, or else
 *   a running one before one still loading, then the one unused longest. Otherwise a new instance goes on a worker with
 *   enough free memory before one where stopping idle instances makes room, each by the fewest instances, then the most
 *   free memory (D412, {@link LocalCapacity}). A worker's free memory is no more than its last reading of its real free
 *   memory, taken at each reconciliation and once an instance runs; a worker with no reading gets nothing.</li>
 *   <li>If no worker can make room that way, the lease is refused. Its blockers are the fewest leases on one worker whose
 *   end would make room, for DEALER to evict; none if ending leases wouldn't make room either.</li>
 *   <li>A lease is LOADING until its instance runs, then READY. If its instance fails to start, or goes, the lease fails
 *   with it, as EVICTED until DECK's API has a failed state (#175).</li>
 *   <li>An instance goes on running after its lease ends, for the next lease on its profile.</li>
 * </ul>
 * The decisions are made under {@link #lock}, from memory; recording and calling workers happen outside it.
 */
@Component
public class LocalServer extends AbstractDeckServer implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(LocalServer.class);

    private final LocalProperties localProperties;
    private final ModelProfileRepository modelProfileRepository;
    private final ModelInstanceRepository modelInstanceRepository;
    private final InferenceServerChats inferenceServerChats;
    /** The workers and their instances. Guarded by {@link #lock}, as the leases are. */
    private final LocalCapacity capacity = new LocalCapacity();
    private final ModelInstanceLifecycle lifecycle;
    private final Reconciler reconciler;
    /** The profiles already warned about for lacking their engine and memory: DEALER reads the offer every few seconds. */
    private final Set<ModelProfileId> profilesWarnedWithoutNeeds = ConcurrentHashMap.newKeySet();
    /** The profiles already warned about for needing more memory than any one worker has. */
    private final Set<ModelProfileId> profilesWarnedTooLarge = ConcurrentHashMap.newKeySet();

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
        this.modelInstanceRepository = modelInstanceRepository;
        this.inferenceServerChats = inferenceServerChats;
        final var freeMemoryReadings = new FreeMemoryReadings(lock, capacity, workerPrograms);
        this.lifecycle = new ModelInstanceLifecycle(
                lock,
                capacity,
                localProperties,
                modelInstanceRepository,
                workerPrograms,
                freeMemoryReadings
        );
        this.reconciler = new Reconciler(
                lock,
                capacity,
                workerRepository,
                modelInstanceRepository,
                workerPrograms,
                freeMemoryReadings,
                lifecycle
        );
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
        lifecycle.startInBackground(lease, instance, placement, profile);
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
            lifecycle.awaitStartInBackground(lease, instance, profile);
        }
        return lease;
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
        final var reconciliation = reconciler.reconcile();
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
        final var reconciliation = reconciler.reconcile();
        log.debug(
                "Reconciled with {} of {} workers: {} live instances",
                reconciliation.answeredWorkers(),
                reconciliation.workers(),
                reconciliation.liveInstances()
        );
    }

}
