package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.Implementation.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.local.service.InferenceServerChats.inferenceServerLabel;
import static com.strgmai.deck.local.service.ModelInstanceLifecycle.pause;
import static com.strgmai.util.Nulls.mapNullable;
import static java.lang.Math.toIntExact;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.LeaseNotReadyException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.service.capacity.LocalCapacity;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnFreeInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnNewInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnNewSplitInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.Refused;
import com.strgmai.deck.local.service.capacity.LocalCapacity.RunningLease;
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
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.WorkerModelName;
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
 * {@link LocalCapacity} makes the decisions, from memory, under the server's lock, which it takes itself; the lease
 * store holds the lock around a lease's grant. Recording and calling workers happen outside it.
 */
@Component
public class LocalServer extends AbstractDeckServer implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(LocalServer.class);

    private final LocalProperties localProperties;
    private final ModelProfileRepository modelProfileRepository;
    private final ModelInstanceRepository modelInstanceRepository;
    private final InferenceServerChats inferenceServerChats;
    /** The workers and their instances, guarded by {@link #lock}, as the leases are: it takes the lock itself. */
    private final LocalCapacity capacity;
    private final ModelInstanceLifecycle lifecycle;
    private final Reconciler reconciler;
    /** The profiles already warned about for lacking their engine and memory: DEALER reads the offer every few seconds. */
    private final Set<ModelProfileId> profilesWarnedWithoutNeeds = ConcurrentHashMap.newKeySet();
    /** The profiles already warned about for needing more memory than any one worker has. */
    private final Set<ModelProfileId> profilesWarnedTooLarge = ConcurrentHashMap.newKeySet();
    /** The profiles whose upstream model name can't be a worker's, already warned about. */
    private final Set<ModelProfileId> profilesWarnedWithoutWorkerModelName =
            ConcurrentHashMap.newKeySet();
    /** The profiles hidden now by the workers' reports or refusals, each warned once until it's offered again. */
    private final Set<ModelProfileId> profilesWarnedUnplaceable = ConcurrentHashMap.newKeySet();

    public LocalServer(
            final DeckProperties properties,
            final LocalProperties localProperties,
            final ModelProfileRepository modelProfileRepository,
            final WorkerRepository workerRepository,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final InferenceServerChats inferenceServerChats,
            final LifecycleThreads lifecycleThreads,
            final ObjectMapper mapper
    ) {
        super(properties, mapper);
        this.localProperties = localProperties;
        this.modelProfileRepository = modelProfileRepository;
        this.modelInstanceRepository = modelInstanceRepository;
        this.inferenceServerChats = inferenceServerChats;
        this.capacity = new LocalCapacity(
                lock,
                leaseStore,
                new MemoryBytes(localProperties.splitOverhead().toBytes()),
                localProperties.reportRetention()
        );
        final var workerReadings = new WorkerReadings(capacity, workerPrograms);
        this.lifecycle = new ModelInstanceLifecycle(
                capacity,
                localProperties,
                modelInstanceRepository,
                workerPrograms,
                workerReadings,
                lifecycleThreads
        );
        this.reconciler = new Reconciler(
                capacity,
                workerRepository,
                modelInstanceRepository,
                workerPrograms,
                workerReadings,
                lifecycle
        );
    }

    /** A profile on offer here can be placed: see {@link #canBePlaced}. */
    @Override
    protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
        final var profile = modelProfileRepository.profileOnOffer(profileId, now())
                .orElseThrow(() -> new UnknownProfileException(profileId));
        final var placeable = canBePlaced(profile);
        warnIfItCantBePlaced(profile, placeable);
        if (!placeable) {
            throw new UnknownProfileException(profileId);
        }
        return profile;
    }

    /**
     * Whether {@code profile} can be placed here: it says which engine it needs and how much memory, its upstream model
     * name can be a worker's (D403), and an instance of it that can serve runs (D423), or one worker that may take a
     * part, holds its model's files and hasn't refused its MAIN part could hold it, or a split could with its MAIN part
     * on such a worker and its HELPER parts on workers that haven't refused one (D409, D419, D421, D424). One that
     * can't is hidden. Until reconciliation has found the workers, none is hidden
     * for want of one.
     */
    // TODO(#433): marked as needing several workers
    private boolean canBePlaced(final ModelProfile profile) {
        final var needs = profile.localNeeds();
        final var modelName = profile.workerModelName();
        return needs != null
                && modelName.isPresent()
                && capacity.canPlace(profile.id(), modelName.get(), needs);
    }

    /**
     * Warns about a profile that can't be placed, {@code placeable} being false, the first time, so an operator learns
     * why it isn't offered. One hidden by the workers' reports or refusals is logged again once it's offered again
     * (D419, D421, D423).
     */
    private void warnIfItCantBePlaced(final ModelProfile profile, final boolean placeable) {
        final var needs = profile.localNeeds();
        final var modelName = profile.workerModelName();
        if (needs == null) {
            if (profilesWarnedWithoutNeeds.add(profile.id())) {
                log.warn(
                        "Profile {} isn't offered: it doesn't say which engine it needs "
                                + "and how much memory, so no worker can be chosen for it",
                        profile.id()
                );
            }
        } else if (modelName.isEmpty()) {
            if (profilesWarnedWithoutWorkerModelName.add(profile.id())) {
                log.warn(
                        "Profile {} isn't offered: its upstream model name, {}, can't be a worker's model name, "
                                + "which has 1 to {} letters, digits, dots, underscores or hyphens",
                        profile.id(),
                        profile.upstreamModelName(),
                        WorkerModelName.MAX_LENGTH
                );
            }
        } else if (!capacity.couldEverHold(needs)) {
            if (profilesWarnedTooLarge.add(profile.id())) {
                log.warn(
                        "Profile {} isn't offered: it needs {} bytes of memory with {}, "
                                + "more than the active workers running it have, even split across them",
                        profile.id(),
                        needs.memoryBytes(),
                        needs.engine()
                );
            }
        } else if (!placeable) {
            if (profilesWarnedUnplaceable.add(profile.id())) {
                warnUnplaceable(profile, modelName.get(), needs);
            }
        } else if (profilesWarnedUnplaceable.remove(profile.id())) {
            log.info("Profile {} is offered again", profile.id());
        }
    }

    /**
     * Says why {@code profile}, whose model is {@code modelName}, can't be placed by the workers' reports or refusals.
     */
    private void warnUnplaceable(
            final ModelProfile profile,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        if (!capacity.hasWorkerHoldingModelFiles(modelName, needs)) {
            log.warn(
                    "Profile {} isn't offered: no active worker that runs {}, by its own report and the deployment's "
                            + "record, holds the files of {}",
                    profile.id(),
                    needs.engine(),
                    modelName
            );
        } else if (capacity.waitsForACopy(profile.id(), modelName, needs)) {
            log.warn(
                    "Profile {} isn't offered: a worker that may run {} could hold it alone, but none holding "
                            + "the files of {} could, and DECK splits no model that one worker could hold",
                    profile.id(),
                    needs.engine(),
                    modelName
            );
        } else {
            log.warn(
                    "Profile {} isn't offered: the workers that may run {}, by their own report and the deployment's "
                            + "record, can't hold it in the roles they haven't refused, even split with its MAIN part "
                            + "on one holding the files of {}",
                    profile.id(),
                    needs.engine(),
                    modelName
            );
        }
    }

    private List<OfferedProfile> offeredProfiles() {
        final var profilesOnOffer = modelProfileRepository.profilesOnOffer(now());
        final var placeableProfiles = profilesOnOffer.stream()
                .filter(this::canBePlaced)
                .toList();
        profilesOnOffer.forEach(profile -> warnIfItCantBePlaced(
                profile,
                placeableProfiles.contains(profile)
        ));
        return placeableProfiles.stream()
                .map(this::offeredProfile)
                .toList();
    }

    /** {@code profile} as DEALER sees it: loaded while an instance of it runs. */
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
                leaseStore.activeLeaseIds(profile.id()).size(),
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

    /** Runs under the server's lock, which the lease store holds around it: see {@link LocalCapacity#grant}. */
    @Override
    protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
        requireLock();
        return switch (capacity.grant(profile, sessionRef, now())) {
            case OnFreeInstance(
                    var lease,
                    var instance,
                    var stateFound,
                    var lastUsedBySession,
                    var workerToAsk
            ) -> {
                log.info(
                        "Lease {} on {} uses instance {}, {}{}",
                        lease.id(),
                        profile.id(),
                        instance.id(),
                        stateFound,
                        lastUsedBySession ? ", which its session used last" : ""
                );
                if (workerToAsk != null) {
                    // found starting by reconciliation, with nothing waiting for it: wait for it now
                    lifecycle.awaitStartInBackground(lease, instance, workerToAsk, profile);
                }
                yield lease;
            }
            case OnNewInstance(var lease, var instance, var placement) -> {
                log.info(
                        "Lease {} on {} gets a new instance on worker {}, which first stops {} idle ones",
                        lease.id(),
                        profile.id(),
                        placement.worker().name(),
                        placement.victims().size()
                );
                lifecycle.startInBackground(lease, instance, placement, profile);
                yield lease;
            }
            case OnNewSplitInstance(var lease, var instance, var victims) -> {
                lifecycle.startSplitInstanceInBackground(lease, instance, victims, profile);
                yield lease;
            }
            case Refused(var blockers, var workersWithTheirLinkDown) -> throw refusal(
                    profile,
                    sessionRef,
                    blockers,
                    workersWithTheirLinkDown
            );
        };
    }

    /**
     * The refusal of a lease on {@code profile} that no worker has room for, naming {@code blockers}, the leases whose end
     * would make room, and {@code workersWithTheirLinkDown}, which a split can't use (D429). It's logged, since an
     * operator may ask why.
     */
    private static LeaseConflictException refusal(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final List<LeaseId> blockers,
            final List<WorkerName> workersWithTheirLinkDown
    ) {
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a profile on offer here has its needs"
        );
        final var workerNames = workersWithTheirLinkDown.stream()
                .map(WorkerName::value)
                .collect(joining(", "));
        final var linkNote = workersWithTheirLinkDown.isEmpty()
                ? ""
                : ". A split can't use a worker whose link is down: " + workerNames;
        log.info(
                "Lease on {} for {} refused: no worker has room for {} bytes with {}; "
                        + "the leases whose end would make room: {}{}",
                profile.id(),
                sessionRef,
                needs.memoryBytes(),
                needs.engine(),
                blockers,
                linkNote
        );
        return new LeaseConflictException(
                "No worker has room for %s%s".formatted(profile.id(), linkNote),
                blockers
        );
    }

    @Override
    public void releaseLease(final LeaseId leaseId) {
        final var at = now();
        capacity.releaseLease(leaseId, at)
                .ifPresent(instanceId -> modelInstanceRepository.markModelInstanceUsed(
                        instanceId,
                        at
                ));
    }

    @Override
    public LeaseSnapshot evictLease(final LeaseId leaseId) {
        final var at = now();
        final var evicted = capacity.evictLease(leaseId, at);
        final var usedInstanceId = evicted.usedInstanceId();
        if (usedInstanceId != null) {
            modelInstanceRepository.markModelInstanceUsed(usedInstanceId, at);
        }
        return evicted.lease();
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
        return capacity.runningLease(leaseId)
                .map(LocalServer::chatTarget);
    }

    /** Where a chat on {@code runningLease} goes: its instance's address, and its engine's key file. */
    private static ChatTarget chatTarget(final RunningLease runningLease) {
        final var leaseRecord = runningLease.lease();
        final var worker = runningLease.mainWorker();
        final var needs = requireNonNull(
                leaseRecord.profile().localNeeds(),
                "a lease here is on a LOCAL profile"
        );
        final var keyFile = requireNonNull(
                worker.inferenceKeyFiles().get(needs.engine()),
                "the deployment authorizes its engine on its worker"
        );
        return new ChatTarget(
                leaseRecord,
                runningLease.instanceId(),
                worker.name(),
                runningLease.address(),
                keyFile
        );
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
