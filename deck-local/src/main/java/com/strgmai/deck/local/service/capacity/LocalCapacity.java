package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.START;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.STOP_TO_MAKE_ROOM;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.WAIT_FOR_START;
import static com.strgmai.deck.local.service.capacity.LiveModelInstance.fromRecord;
import static com.strgmai.deck.local.service.capacity.LiveModelInstance.planned;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.util.Uuids.uuidV7;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LeaseStore;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.api.model.LinkState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The LOCAL server's view of its workers and the instances on them, and where a new instance goes (the domain model's
 * "Choosing workers for a lease", splits included). It never reads the database or calls a worker, so a decision and the
 * reservation it makes happen together.
 * <p>
 * The server's lock guards it, as it guards the leases, so a placement and the lease it's for are decided together. Each
 * of its methods takes that lock itself, and it's the only class that changes an instance, so nothing changes its state
 * without the lock; the server holds the lock around a lease's grant, which calls several of them.
 * <p>
 * Its decisions follow {@link WorkerChoice}'s rules, over a snapshot it takes under the lock.
 */
public final class LocalCapacity {
    private static final Logger log = LoggerFactory.getLogger(LocalCapacity.class);
    /** A start, or a wait for one: what a running instance, or a failed start, finishes. */
    private static final Set<InstanceOperation> START_OR_WAIT = Set.of(START, WAIT_FOR_START);
    /** A stop to make room: what a victim's stop finishes, or a start that gave up its victims. */
    private static final Set<InstanceOperation> STOP_FOR_ROOM = Set.of(STOP_TO_MAKE_ROOM);

    /** The server's lock, which guards everything here, and the leases. */
    private final Object lock;
    /** The server's leases, which the instances' leases are, and which end or become ready with them. */
    private final LeaseStore leaseStore;
    /** The memory a split needs on top of its model's, for each worker past the first (D409). */
    private final MemoryBytes splitOverhead;
    /** How long a worker's last report counts for the offer once its readings fail, from its last good reading. */
    private final Duration reportRetention;
    private final ChangeCounter changeCounter = new ChangeCounter();
    private List<Worker> workers = List.of();
    private final List<LiveModelInstance> modelInstances = new ArrayList<>();
    /** The change at which each instance removed lately went: records read before then don't bring it back. */
    private final Map<ModelInstanceId, Long> removedAt = new HashMap<>();
    /**
     * For each worker, its refusals: the profiles' parts it isn't given again, by role. They last until it reports a
     * changed configuration, or until the server restarts (D424, D426).
     */
    private final Map<WorkerId, Set<Refusal>> refusals = new HashMap<>();
    /**
     * What each worker's program last reported of its configuration revision, which may be none (D426). It outlives
     * {@code reportRetention} on purpose, and ends only when the server restarts. A worker that restarts with a fixed
     * configuration may give no reading for a while, and its next reading must still show the change.
     */
    private final Map<WorkerId, ReportedRevision> reportedConfigurationRevisions = new HashMap<>();
    /** Each worker's real free memory, as its program last read it (D408); none for a worker that didn't give a reading. */
    private final Map<WorkerId, FreeMemoryBytes> reportedFreeMemory = new HashMap<>();
    /**
     * What DECK keeps of each worker's last reading that worked: its engines, its link's state and its models' files
     * (D419, D421, D429). It's kept for the offer for {@code reportRetention} after that reading, then dropped, so a
     * worker that stays away stops keeping its profiles offered.
     */
    private final Map<WorkerId, KeptReport> keptReports = new HashMap<>();

    /**
     * A view guarded by {@code lock}, the server's lock, which guards its leases, in {@code leaseStore}, too. A split adds
     * {@code splitOverhead} for each worker past the first (D409). A worker's last report counts for the offer for
     * {@code reportRetention} once its readings fail (D419).
     */
    public LocalCapacity(
            final Object lock,
            final LeaseStore leaseStore,
            final MemoryBytes splitOverhead,
            final Duration reportRetention
    ) {
        this.lock = lock;
        this.leaseStore = leaseStore;
        this.splitOverhead = splitOverhead;
        this.reportRetention = reportRetention;
    }

    List<LiveModelInstance> modelInstances() {
        synchronized (lock) {
            return List.copyOf(modelInstances);
        }
    }

    /** The number of the latest change to this view, which reconciliation notes before it reads the records. */
    public long lastChange() {
        synchronized (lock) {
            return changeCounter.last();
        }
    }

    /**
     * Takes the workers, and the live instances' records, which reconciliation read once change {@code readAfter} had
     * happened. An instance with work under way, or changed since, is left as the server knows it, since its record may
     * be older; every other takes its record's state, or goes if it has none. A record the view doesn't know is added,
     * unless its instance was removed since. Returns the leases whose instances have gone.
     */
    List<LeaseRecord> refreshFrom(
            final List<Worker> newWorkers,
            final List<ModelInstance> records,
            final long readAfter
    ) {
        synchronized (lock) {
            workers = List.copyOf(newWorkers);
            final Map<ModelInstanceId, ModelInstance> recordsById = records.stream()
                    .collect(toMap(ModelInstance::id, Function.identity()));
            final List<LiveModelInstance> goneInstances = new ArrayList<>();
            modelInstances.stream()
                    .filter(instance -> !instance.hasOperationUnderWay())
                    .forEach(instance -> {
                        if (instance.changedSince(readAfter)) {
                            log.debug(
                                    "Instance {} changed after reconciliation read the records: left for the next one",
                                    instance.id()
                            );
                        } else {
                            recordOf(instance, recordsById).ifPresentOrElse(
                                    record -> takeRecordState(instance, record),
                                    () -> goneInstances.add(instance)
                            );
                        }
                    });
            goneInstances.forEach(this::remove);
            removedAt.values().removeIf(change -> change <= readAfter);
            final Set<ModelInstanceId> knownIds = modelInstances.stream()
                    .map(LiveModelInstance::id)
                    .collect(toCollection(HashSet::new));
            knownIds.addAll(removedAt.keySet());
            records.stream()
                    .filter(record -> !knownIds.contains(record.id()))
                    .map(record -> fromRecord(changeCounter, record))
                    .forEach(modelInstances::add);
            return goneInstances.stream()
                    .flatMap(instance -> Optional.ofNullable(instance.lease()).stream())
                    .toList();
        }
    }

    /** {@code instance}'s record among {@code recordsById}: none for a new one whose plan isn't recorded yet, or one that's gone. */
    private static Optional<ModelInstance> recordOf(
            final LiveModelInstance instance,
            final Map<ModelInstanceId, ModelInstance> recordsById
    ) {
        return Optional.ofNullable(recordsById.get(instance.id()));
    }

    /** {@code instance}, unchanged since its record was read, takes the record's state: what reconciliation settled. */
    private static void takeRecordState(
            final LiveModelInstance instance,
            final ModelInstance record
    ) {
        if (instance.state() != record.state()) {
            log.debug(
                    "Instance {} takes its record's state, {}, in place of {}",
                    record.id(),
                    record.state(),
                    instance.state()
            );
        }
        instance.follow(record);
    }

    /** A free instance of {@code profileId} for a new lease of {@code sessionRef}: see {@link WorkerChoice#freeInstanceOf}. */
    Optional<LiveModelInstance> freeInstanceOf(
            final ModelProfileId profileId,
            final SessionRef sessionRef
    ) {
        synchronized (lock) {
            return workerChoice().freeInstanceOf(profileId, sessionRef)
                    .map(this::instance);
        }
    }

    /** The worker {@code instance}'s MAIN part is on, which answers its requests. */
    public Worker mainWorkerOf(final LiveModelInstance instance) {
        synchronized (lock) {
            return worker(instance.mainWorkerId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Instance %s is on worker %s, which DECK doesn't know"
                                    .formatted(instance.id(), instance.mainWorkerId())
                    ));
        }
    }

    /** The worker {@code part} is on. */
    public Worker workerOf(final ModelInstancePart part) {
        synchronized (lock) {
            return worker(part.workerId())
                    .orElseThrow(() -> new IllegalStateException(
                            "A part is on worker %s, which DECK doesn't know".formatted(part.workerId())
                    ));
        }
    }

    private Optional<Worker> worker(final WorkerId workerId) {
        return workers.stream()
                .filter(worker -> worker.id().equals(workerId))
                .findFirst();
    }

    /** The instances on a disabled worker with nothing under way that can still serve, which reconciliation stops. */
    List<LiveModelInstance> onDisabledWorkers() {
        synchronized (lock) {
            return workerChoice().onDisabledWorkers().stream()
                    .map(this::instance)
                    .toList();
        }
    }

    /**
     * Whether an instance of {@code profileId}, whose model is {@code modelName} and which needs {@code needs}, can be
     * placed here: an instance of it that can serve runs (D423); or one worker that may take a part, holds the model's
     * files and hasn't refused its MAIN part could hold it; or, when no worker that may take a part and hasn't refused
     * its MAIN part could hold it alone, with or without the files, a split could. That split has its MAIN part on such
     * a worker holding the files, and its HELPER parts on workers that haven't refused one (D409, D419, D421, D424).
     * Until reconciliation has found the workers, any can. A link that is down doesn't change it. DECK refuses a lease
     * that only a split over such a link could hold, and DEALER keeps the request's place (D429).
     */
    public boolean canPlace(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        synchronized (lock) {
            final var workerChoice = workerChoice();
            return workers.isEmpty()
                    || workerChoice.hasServingInstanceOf(profileId)
                    || workerChoice.fitsOneWorkerHoldingModelFiles(profileId, modelName, needs)
                    || !workerChoice.fitsOneWorkerThatMayTakeIt(profileId, needs)
                    && workerChoice.couldSplit(profileId, modelName, needs, splitOverhead);
        }
    }

    /**
     * Whether some worker that may take a part needing the engine {@code needs} name holds the files of
     * {@code modelName}.
     */
    public boolean hasWorkerHoldingModelFiles(
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        synchronized (lock) {
            return workerChoice().hasWorkerHoldingModelFiles(modelName, needs);
        }
    }

    /**
     * Whether one worker, or a split over several, could ever hold an instance needing {@code needs}, by their size alone,
     * whether or not they refused one; any could until the workers are found.
     */
    public boolean couldEverHold(final LocalProfileNeeds needs) {
        synchronized (lock) {
            final var workerChoice = workerChoice();
            return workers.isEmpty()
                    || workerChoice.fitsOneWorker(needs)
                    || workerChoice.fitsSplit(needs, splitOverhead);
        }
    }

    /**
     * {@code worker} refused to start a part of {@code profileId} in {@code role}: it isn't given that profile's parts
     * in that role, a one-worker instance counting as a MAIN part (D424). The refusal lasts until the worker reports a
     * change of its configuration revision, or until the server restarts (D426).
     */
    public void refuse(
            final WorkerId workerId,
            final ModelProfileId profileId,
            final InstanceRole role
    ) {
        synchronized (lock) {
            refusals.computeIfAbsent(workerId, id -> new HashSet<>())
                    .add(new Refusal(profileId, role));
        }
    }

    /**
     * Whether an instance of {@code profileId}, whose model is {@code modelName}, waits for a copy of its files: a
     * worker that may take a part could hold it alone, but none holding the files could, and it isn't split (D420).
     */
    public boolean waitsForACopy(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        synchronized (lock) {
            final var workerChoice = workerChoice();
            return workerChoice.fitsOneWorkerThatMayTakeIt(profileId, needs)
                    && !workerChoice.fitsOneWorkerHoldingModelFiles(profileId, modelName, needs);
        }
    }

    /** Where a new instance of {@code profileId} goes: see the overload, with no worker left out. */
    public Optional<ModelInstancePlacement> placementFor(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        synchronized (lock) {
            return placementFor(profileId, modelName, needs, ExcludedWorkers.NONE);
        }
    }

    /**
     * Where a new instance of {@code profileId} goes, on a worker {@code excludedWorkers} don't leave out: see
     * {@link WorkerChoice#placementFor}.
     */
    Optional<ModelInstancePlacement> placementFor(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers
    ) {
        synchronized (lock) {
            return workerChoice().placementFor(profileId, modelName, needs, excludedWorkers)
                    .map(this::placement);
        }
    }

    /**
     * {@code workerId}'s program reports {@code reading}, its real free memory and the engines it runs, and its models'
     * files as {@code modelFiles}, all asked for at {@code askedAt} (D408, D419, D421). A {@code link_down} answer to a
     * start that DECK sent after {@code askedAt} is newer, so its link state stands (D429). If what it reports of its
     * configuration revision changed since its last reading, its refusals end, since their cause may be fixed (D426).
     * That covers a new revision, and a revision that appears or goes, since only a restart of the worker changes it.
     * The first reading since the server started has nothing to compare with, and ends nothing.
     */
    public void reportReading(
            final WorkerId workerId,
            final WorkerReading reading,
            final WorkerModelFiles modelFiles,
            final Instant askedAt
    ) {
        synchronized (lock) {
            reportedFreeMemory.put(workerId, reading.freeMemory());
            final var previousKeptReport = keptReports.get(workerId);
            var linkState = reading.linkState();
            var linkStateAt = askedAt;
            if (previousKeptReport != null && previousKeptReport.linkStateAt().isAfter(askedAt)) {
                // a link_down answer to a start sent after DECK asked for this reading is newer, so it stands
                linkState = previousKeptReport.linkState();
                linkStateAt = previousKeptReport.linkStateAt();
            }
            keptReports.put(
                    workerId,
                    new KeptReport(askedAt, reading.engines(), linkState, linkStateAt, modelFiles)
            );
            final var previousLinkState = previousKeptReport == null
                    ? UP
                    : previousKeptReport.linkState();
            if (linkState != previousLinkState) {
                logLinkChange(workerId, linkState);
            }
            final var revision = new ReportedRevision(reading.configurationRevision());
            final var previousRevision = reportedConfigurationRevisions.put(workerId, revision);
            if (previousRevision != null && !previousRevision.equals(revision)) {
                endRefusals(workerId, previousRevision, revision);
            }
        }
    }

    /**
     * {@code workerId}'s program answered that its link is down, to a start that DECK sent at {@code askedAt}. If DECK
     * asked for its kept reading before that, the link counts as down until the next reading. Then no split uses the
     * worker (D429). A worker with no kept report already counts as down, so nothing changes for it.
     */
    public void reportLinkDown(final WorkerId workerId, final Instant askedAt) {
        synchronized (lock) {
            final var keptReport = keptReports.get(workerId);
            if (keptReport != null && keptReport.linkStateAt().isBefore(askedAt)) {
                keptReports.put(workerId, keptReport.withLinkDown(askedAt));
                if (keptReport.linkState() != DOWN) {
                    logLinkChange(workerId, DOWN);
                }
            }
        }
    }

    /**
     * {@code workerId}'s link now counts as {@code linkState}, from a reading or a {@code link_down} answer, which
     * decides its parts of splits (D429).
     */
    private void logLinkChange(final WorkerId workerId, final LinkState linkState) {
        if (linkState == DOWN) {
            log.warn(
                    "Worker {}'s link is down, so DECK gives it no part of a split until a reading says it's up",
                    workerName(workerId)
            );
        } else {
            log.info(
                    "Worker {}'s link is up again, so DECK may give it parts of splits",
                    workerName(workerId)
            );
        }
    }

    /**
     * {@code workerId}'s configuration changed from {@code previousRevision} to {@code revision}: its refusals end.
     * Under the lock.
     */
    private void endRefusals(
            final WorkerId workerId,
            final ReportedRevision previousRevision,
            final ReportedRevision revision
    ) {
        // a worker's set holds at least one refusal, or the worker has none
        final var endedRefusals = refusals.remove(workerId);
        if (endedRefusals == null) {
            return;
        }
        final var endedParts = endedRefusals.stream()
                .map(refusal -> "%s's %s parts".formatted(
                        refusal.profileId(),
                        refusal.role().getValue()
                ))
                .sorted()
                .collect(joining(", "));
        log.info(
                "Worker {} reports a changed configuration, revision {} after {}, so its refusals end: DECK may give "
                        + "it {} again",
                workerName(workerId),
                revision,
                previousRevision,
                endedParts
        );
    }

    /** {@code workerId}'s name, or its id if the server doesn't know it any more. Under the lock. */
    private String workerName(final WorkerId workerId) {
        return worker(workerId)
                .map(Worker::name)
                .map(Object::toString)
                .orElse(workerId.toString());
    }

    /**
     * What a worker's reading said of its configuration revision: the revision, or none, from a worker before
     * worker.yaml 0.5.0. Its text is the revision, or "none".
     */
    private record ReportedRevision(@Nullable ConfigurationRevision configurationRevision) {
        @Override
        public String toString() {
            return configurationRevision == null ? "none" : configurationRevision.toString();
        }
    }

    /**
     * {@code workerId} didn't give a reading of its status or its models at {@code now}: it gets no placement until it
     * does (D411, D419). Its last report of its engines and models stays, so the profiles it holds stay offered, until
     * {@code reportRetention} has passed since that report; then it goes too.
     */
    public void forgetReading(final WorkerId workerId, final Instant now) {
        synchronized (lock) {
            reportedFreeMemory.remove(workerId);
            final var keptReport = keptReports.get(workerId);
            if (keptReport == null || now.isBefore(keptReport.reportedAt().plus(reportRetention))) {
                return;
            }
            keptReports.remove(workerId);
            log.info(
                    "Worker {} has given no reading since {}, more than {} ago, so its last report of its engines and "
                            + "models goes too: the profiles it held stop counting it until it reports again",
                    workerName(workerId),
                    keptReport.reportedAt(),
                    reportRetention
            );
        }
    }

    /** The leases whose end would make room for an instance of {@code profileId}: see {@link WorkerChoice#leasesInTheWay}. */
    List<LeaseId> leasesInTheWay(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        synchronized (lock) {
            return workerChoice().leasesInTheWay(profileId, modelName, needs);
        }
    }

    /** A snapshot of this view, to choose workers by. Under the lock. */
    private WorkerChoice workerChoice() {
        return new WorkerChoice(
                workers,
                modelInstances.stream()
                        .map(LiveModelInstance::facts)
                        .toList(),
                reportedFreeMemory,
                keptReports,
                refusals
        );
    }

    /** The live instance a choice named. Under the lock. */
    private LiveModelInstance instance(final ModelInstanceId instanceId) {
        return modelInstances.stream()
                .filter(instance -> instance.id().equals(instanceId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "A choice named instance %s, which isn't here".formatted(instanceId)
                ));
    }

    /** The placement a choice made: its worker, and the live instances to stop there. Under the lock. */
    private ModelInstancePlacement placement(final WorkerChoice.Choice choice) {
        return new ModelInstancePlacement(
                choice.worker(),
                choice.victimIds().stream()
                        .map(this::instance)
                        .toList()
        );
    }

    /**
     * Reserves {@code placement} for a new instance of {@code profileId} for {@code lease}, which needs
     * {@code neededMemory}, with an id chosen now: its victims are marked stopping, each with its stop under way, and the
     * new instance has its start under way.
     */
    LiveModelInstance reserve(
            final ModelInstancePlacement placement,
            final ModelProfileId profileId,
            final MemoryBytes neededMemory,
            final LeaseRecord lease,
            final Instant now
    ) {
        synchronized (lock) {
            beginStopsToMakeRoom(placement.victims());
            final var instance = planned(
                    changeCounter,
                    new ModelInstanceId(uuidV7(now)),
                    profileId,
                    List.of(new ModelInstancePart(placement.worker().id(), MAIN, neededMemory, Share.WHOLE)),
                    lease,
                    now
            );
            modelInstances.add(instance);
            return instance;
        }
    }

    /** Marks {@code victims} stopping, each with its stop to make room under way; each must be idle. Under the lock. */
    private void beginStopsToMakeRoom(final List<LiveModelInstance> victims) {
        victims.stream()
                .filter(victim -> !victim.isIdle())
                .findFirst()
                .ifPresent(busyVictim -> {
                    throw new IllegalStateException(
                            "Instance %s can't be stopped to make room: it isn't idle".formatted(busyVictim.id())
                    );
                });
        victims.forEach(victim -> {
            victim.setState(STOPPING);
            victim.begin(STOP_TO_MAKE_ROOM);
        });
    }

    /**
     * Reserves {@code split} for a new instance of {@code profileId} for {@code lease}, with an id chosen now: its victims,
     * returned, are marked stopping, each with its stop under way, and the new instance has its start under way. Under the
     * lock.
     */
    private SplitReservation reserveSplitInstance(
            final WorkerChoice.SplitChoice split,
            final ModelProfileId profileId,
            final LeaseRecord lease,
            final Instant now
    ) {
        final var victims = split.victimIds().stream()
                .map(this::instance)
                .toList();
        beginStopsToMakeRoom(victims);
        final var instance = planned(
                changeCounter,
                new ModelInstanceId(uuidV7(now)),
                profileId,
                split.parts(),
                lease,
                now
        );
        modelInstances.add(instance);
        return new SplitReservation(instance, victims);
    }

    /** A split instance reserved, and the idle instances to stop first to make room for it. */
    private record SplitReservation(LiveModelInstance instance, List<LiveModelInstance> victims) {}

    /** Takes {@code instance} out of the view, once nothing of it is left on its workers. */
    public void remove(final LiveModelInstance instance) {
        synchronized (lock) {
            modelInstances.remove(instance);
            removedAt.put(instance.id(), changeCounter.next());
        }
    }

    /** The instance {@code leaseId} uses, if any. */
    Optional<LiveModelInstance> instanceLeasedBy(final LeaseId leaseId) {
        synchronized (lock) {
            return modelInstances.stream()
                    .filter(instance -> instance.isLeasedBy(leaseId))
                    .findFirst();
        }
    }

    /** The ids of the instances with an operation under way, which reconciliation leaves to it. */
    public Set<ModelInstanceId> idsWithOperationUnderWay() {
        synchronized (lock) {
            return modelInstances.stream()
                    .filter(LiveModelInstance::hasOperationUnderWay)
                    .map(LiveModelInstance::id)
                    .collect(toSet());
        }
    }

    /** Whether its profile is LOADED: see {@link WorkerChoice#hasLoadedInstanceOf} (D429). */
    public boolean isLoaded(final ModelProfileId profileId) {
        synchronized (lock) {
            return workerChoice().hasLoadedInstanceOf(profileId);
        }
    }

    /**
     * Grants a lease of {@code sessionRef} on {@code profile} at {@code now}, and registers it, under the lock, with the
     * decision: on a free instance of the profile, if there is one ({@link #freeInstanceOf}); otherwise on a new instance
     * reserved at the profile's placement ({@link #placementFor}), its victims marked stopping; otherwise it's refused,
     * naming the leases whose end would make room ({@link #leasesInTheWay}).
     */
    public Grant grant(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final Instant now
    ) {
        synchronized (lock) {
            final var needs = requireNonNull(
                    profile.localNeeds(),
                    "a profile on offer here has its needs"
            );
            final var modelName = profile.workerModelName()
                    .orElseThrow(() -> new IllegalStateException(
                            "A profile on offer here has a worker's model name"
                    ));
            final var freeInstance = freeInstanceOf(profile.id(), sessionRef);
            if (freeInstance.isPresent()) {
                return grantOnFreeInstance(profile, sessionRef, freeInstance.get());
            }
            final var placement = placementFor(profile.id(), modelName, needs);
            if (placement.isEmpty()) {
                return grantOnSplitInstance(profile, modelName, sessionRef, needs, now)
                        .orElseGet(() -> new Refused(
                                leasesInTheWay(profile.id(), modelName, needs),
                                workersASplitCantUse(profile.id(), needs)
                        ));
            }
            // TODO(#172): a lease waiting for its room is WAITING_FOR_ROOM, not LOADING
            final var lease = leaseStore.register(profile, sessionRef, LOADING);
            final var instance = reserve(
                    placement.get(),
                    profile.id(),
                    needs.memoryBytes(),
                    lease,
                    now
            );
            return new OnNewInstance(lease, instance, placement.get());
        }
    }

    /**
     * The workers that could take a part of a split of {@code profileId}, but whose last reading says their link is
     * down (D429). None if one worker could hold its {@code needs}, since then it isn't split. Under the lock.
     */
    private List<WorkerName> workersASplitCantUse(
            final ModelProfileId profileId,
            final LocalProfileNeeds needs
    ) {
        final var workerChoice = workerChoice();
        return workerChoice.fitsOneWorkerThatMayTakeIt(profileId, needs)
                ? List.of()
                : workerChoice.workersWhoseLinkIsDown(needs.engine());
    }

    /**
     * A lease on a new instance split over several workers (D409), for a profile no one worker that may take a part and
     * hasn't refused its MAIN part could ever hold, with or without the model's files. A model one worker could hold
     * isn't split, since a split slows every token (D270, D420). Once every such worker has refused its MAIN part, the
     * model is split over the others (D424). Granted if {@link WorkerChoice#splitFor} finds workers with room for it.
     * Under the lock.
     */
    private Optional<Grant> grantOnSplitInstance(
            final ModelProfile profile,
            final WorkerModelName modelName,
            final SessionRef sessionRef,
            final LocalProfileNeeds needs,
            final Instant now
    ) {
        final var workerChoice = workerChoice();
        if (workerChoice.fitsOneWorkerThatMayTakeIt(profile.id(), needs)) {
            return empty();
        }
        return workerChoice.splitFor(
                        profile.id(),
                        modelName,
                        needs,
                        splitOverhead,
                        ExcludedWorkers.NONE
                )
                .map(split -> {
                    // TODO(#172): a lease waiting for its room is WAITING_FOR_ROOM, not LOADING
                    final var lease = leaseStore.register(profile, sessionRef, LOADING);
                    final var reservation = reserveSplitInstance(split, profile.id(), lease, now);
                    return new OnNewSplitInstance(lease, reservation.instance(), reservation.victims());
                });
    }

    /**
     * A lease on free {@code instance}: ready at once if it runs, or once its start finishes. One found starting by
     * reconciliation, with nothing waiting for it, has a wait for its start begun now. Under the lock.
     */
    private OnFreeInstance grantOnFreeInstance(
            final ModelProfile profile,
            final SessionRef sessionRef,
            final LiveModelInstance instance
    ) {
        final var stateFound = instance.state();
        final var lease = leaseStore.register(
                profile,
                sessionRef,
                stateFound == RUNNING ? READY : LOADING
        );
        final var lastUsedBySession = instance.wasLastUsedBy(sessionRef);
        instance.attach(lease);
        if (stateFound == RUNNING || instance.hasOperationUnderWay()) {
            return new OnFreeInstance(lease, instance, stateFound, lastUsedBySession, null);
        }
        instance.begin(WAIT_FOR_START);
        return new OnFreeInstance(
                lease,
                instance,
                stateFound,
                lastUsedBySession,
                mainWorkerOf(instance)
        );
    }

    /** What a grant decided: the lease on a free instance, or on a new one, or a refusal. */
    public sealed interface Grant permits OnFreeInstance, OnNewInstance, OnNewSplitInstance, Refused {}

    /**
     * A lease on a free instance, found in {@code stateFound}, which its session used last if {@code lastUsedBySession}.
     * {@code workerToAsk} is the worker to ask how its start goes, when the grant began the wait for it; none otherwise.
     */
    public record OnFreeInstance(
            LeaseRecord lease,
            LiveModelInstance instance,
            ModelInstanceState stateFound,
            boolean lastUsedBySession,
            @Nullable Worker workerToAsk
    ) implements Grant {}

    /** A lease on a new instance, reserved at {@code placement}, whose start is under way. */
    public record OnNewInstance(
            LeaseRecord lease,
            LiveModelInstance instance,
            ModelInstancePlacement placement
    ) implements Grant {}

    /**
     * A lease on a new instance split over several workers, reserved by its parts, whose start is under way, and the idle
     * instances, marked stopping, to stop first to make room for it.
     */
    public record OnNewSplitInstance(
            LeaseRecord lease,
            LiveModelInstance instance,
            List<LiveModelInstance> victims
    ) implements Grant {
        public OnNewSplitInstance {
            victims = List.copyOf(victims);
        }
    }

    /**
     * No worker has room. It names the leases whose end would make room, the fewest on one worker. It also names the
     * workers that a split can't use, because their link is down (D429).
     */
    public record Refused(
            List<LeaseId> blockers,
            List<WorkerName> workersWithTheirLinkDown
    ) implements Grant {
        public Refused {
            blockers = List.copyOf(blockers);
            workersWithTheirLinkDown = List.copyOf(workersWithTheirLinkDown);
        }
    }

    /** Releases lease {@code leaseId}, and frees the instance it used, if any, at {@code now}; returns that instance's id. */
    public Optional<ModelInstanceId> releaseLease(final LeaseId leaseId, final Instant now) {
        synchronized (lock) {
            leaseStore.release(leaseId);
            return detachInstanceLeasedBy(leaseId, now);
        }
    }

    /** Evicts lease {@code leaseId}, and frees the instance it used, if any, at {@code now}. */
    public EvictedLease evictLease(final LeaseId leaseId, final Instant now) {
        synchronized (lock) {
            final var lease = leaseStore.evict(leaseId);
            return new EvictedLease(lease, detachInstanceLeasedBy(leaseId, now).orElse(null));
        }
    }

    /** An evicted lease, as it was then, and the instance it used, if any, to record its last use. */
    public record EvictedLease(LeaseSnapshot lease, @Nullable ModelInstanceId usedInstanceId) {}

    /** Frees the instance {@code leaseId} used, if any, at {@code now}, and returns its id. Under the lock. */
    private Optional<ModelInstanceId> detachInstanceLeasedBy(
            final LeaseId leaseId,
            final Instant now
    ) {
        final var usedInstance = instanceLeasedBy(leaseId);
        usedInstance.ifPresent(instance -> instance.detach(now));
        return usedInstance.map(LiveModelInstance::id);
    }

    /**
     * Active lease {@code leaseId}, once its instance runs: where a chat on it goes. None while the instance loads; throws
     * if the lease has ended or is unknown.
     */
    public Optional<RunningLease> runningLease(final LeaseId leaseId) {
        synchronized (lock) {
            final var lease = leaseStore.activeLease(leaseId);
            return instanceLeasedBy(leaseId)
                    .filter(instance -> instance.state() == RUNNING)
                    .flatMap(instance -> runningLease(lease, instance));
        }
    }

    /** {@code lease} on running {@code instance}; none if the instance has no address. */
    private Optional<RunningLease> runningLease(
            final LeaseRecord lease,
            final LiveModelInstance instance
    ) {
        return Optional.ofNullable(instance.address())
                .map(address -> new RunningLease(
                        lease,
                        instance.id(),
                        mainWorkerOf(instance),
                        address
                ));
    }

    /** A lease on a running instance: the lease, its instance's id, the worker its MAIN part is on, and its address. */
    public record RunningLease(
            LeaseRecord lease,
            ModelInstanceId instanceId,
            Worker mainWorker,
            InferenceServerAddress address
    ) {}

    /** {@code instance}'s record is starting: its worker is asked to start it next. */
    public void markStarting(final LiveModelInstance instance) {
        synchronized (lock) {
            instance.setState(STARTING);
        }
    }

    /** {@code instance} runs, at {@code address}: its start has finished, and its lease, if it still has one, is ready. */
    public void markRunning(
            final LiveModelInstance instance,
            final InferenceServerAddress address
    ) {
        synchronized (lock) {
            instance.markRunning(address);
            final var lease = instance.lease();
            if (lease != null) {
                leaseStore.markReady(lease);
            }
            instance.finishOperation(START_OR_WAIT);
        }
    }

    /** {@code instance}'s start, or the wait for one, has finished: reconciliation may settle it again. */
    public void finishStart(final LiveModelInstance instance) {
        synchronized (lock) {
            instance.finishOperation(START_OR_WAIT);
        }
    }

    /**
     * {@code instance}'s start, or the wait for one, failed, at {@code now}. Its lease, if it still has one, fails and
     * lets it go. It's left stopping if a worker may run it ({@code mayRun}), or leaves the view if nothing of it runs.
     * The stops of {@code victims} are left to reconciliation. Returns the lease that failed, if any.
     */
    public Optional<LeaseRecord> failStart(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final boolean mayRun,
            final Instant now
    ) {
        synchronized (lock) {
            final var lease = Optional.ofNullable(instance.lease());
            lease.ifPresent(failedLease -> {
                leaseStore.fail(failedLease);
                instance.detach(now);
            });
            if (mayRun) {
                instance.setState(STOPPING);
            } else {
                remove(instance);
            }
            victims.forEach(victim -> victim.finishOperation(STOP_FOR_ROOM));
            return lease;
        }
    }

    /**
     * {@code placement}'s worker couldn't take {@code instance}, before anything was recorded or started there: the
     * instance leaves the view, and its victims are left as reconciliation finds them. Its lease, if it still has one, gets
     * a new instance of {@code profileId}, whose model is {@code modelName} and which needs {@code needs},
     * reserved at {@code now} on a worker {@code excludedWorkers} don't leave out; or fails, if none is left.
     */
    public Relocation relocate(
            final LiveModelInstance instance,
            final ModelInstancePlacement placement,
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers,
            final Instant now
    ) {
        synchronized (lock) {
            final var lease = instance.lease();
            remove(instance);
            placement.victims().forEach(victim -> victim.finishOperation(STOP_FOR_ROOM));
            return moveLease(lease, profileId, modelName, needs, excludedWorkers, now);
        }
    }

    /**
     * {@code instance}'s start was turned down, after the instance was recorded, for a reason that passes. Either its
     * MAIN part lacked the model's files (D422), or its worker's link was down for a split's part (D429). If a part of
     * the instance may still run ({@code mayRun}), the instance stays stopping. Otherwise it leaves the view. Its
     * victims are left as reconciliation finds them.
     * <p>
     * If the instance still has its lease, the lease gets a new instance of the same kind, on one worker or split. That
     * instance goes only on workers that {@code excludedWorkers} don't leave out, in the roles they don't leave them
     * out of. If none is left, the lease fails (D425). The refusal's cause can pass, so the lease isn't failed while
     * another worker can take it. One hold of the lock frees the old instance's memory and reserves the new instance.
     * So no other lease can take that memory in between.
     */
    public LeaseRelocation relocateLeaseOfFailedStart(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final boolean mayRun,
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers,
            final Instant now
    ) {
        synchronized (lock) {
            final var lease = instance.lease();
            endFailedStart(instance, victims, mayRun, now);
            if (!instance.isSplit()) {
                return moveLease(lease, profileId, modelName, needs, excludedWorkers, now);
            }
            return moveLeaseToASplit(lease, profileId, modelName, needs, excludedWorkers, now);
        }
    }

    /**
     * {@code lease}, if any, gets a new instance on a worker {@code excludedWorkers} don't leave out, or fails. Under
     * the lock.
     */
    private Relocation moveLease(
            final @Nullable LeaseRecord lease,
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers,
            final Instant now
    ) {
        if (lease == null) {
            return new LeaseEnded();
        }
        final var placementElsewhere = placementFor(
                profileId,
                modelName,
                needs,
                excludedWorkers
        );
        if (placementElsewhere.isEmpty()) {
            leaseStore.fail(lease);
            return new LeaseFailed(lease);
        }
        final var nextInstance = reserve(
                placementElsewhere.get(),
                profileId,
                needs.memoryBytes(),
                lease,
                now
        );
        return new LeaseMoved(lease, nextInstance, placementElsewhere.get());
    }

    /**
     * A failed start's instance, recorded already: its lease, if any, is detached but not failed; the instance is left
     * stopping, its start over, for reconciliation, if a part may still run, or leaves the view otherwise; its victims
     * are left to reconciliation. Under the lock.
     */
    private void endFailedStart(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final boolean mayRun,
            final Instant now
    ) {
        if (instance.lease() != null) {
            instance.detach(now);
        }
        if (mayRun) {
            instance.setState(STOPPING);
            instance.finishOperation(START_OR_WAIT);
        } else {
            remove(instance);
        }
        victims.forEach(victim -> victim.finishOperation(STOP_FOR_ROOM));
    }

    /**
     * A split's worker couldn't take its part of {@code instance}, before anything was recorded or started: the
     * instance leaves the view, and its victims not yet stopped are left as reconciliation finds them. Its lease, if it
     * still has one, gets a new split instance of {@code profileId}, whose model is {@code modelName} and
     * which needs {@code needs}, reserved at {@code now} on workers {@code excludedWorkers} don't leave out, in the
     * roles they don't leave them out of (D411); or fails, if no split is left.
     */
    public SplitRelocation relocateSplit(
            final LiveModelInstance instance,
            final List<LiveModelInstance> victims,
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers,
            final Instant now
    ) {
        synchronized (lock) {
            final var lease = instance.lease();
            remove(instance);
            victims.forEach(victim -> victim.finishOperation(STOP_FOR_ROOM));
            return moveLeaseToASplit(lease, profileId, modelName, needs, excludedWorkers, now);
        }
    }

    /**
     * {@code lease}, if any, gets a new split on workers {@code excludedWorkers} don't leave out, in the roles they
     * don't leave them out of, or fails. Under the lock.
     */
    private SplitRelocation moveLeaseToASplit(
            final @Nullable LeaseRecord lease,
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers,
            final Instant now
    ) {
        if (lease == null) {
            return new LeaseEnded();
        }
        final var splitElsewhere = workerChoice().splitFor(
                profileId,
                modelName,
                needs,
                splitOverhead,
                excludedWorkers
        );
        if (splitElsewhere.isEmpty()) {
            leaseStore.fail(lease);
            return new LeaseFailed(lease);
        }
        final var reservation = reserveSplitInstance(splitElsewhere.get(), profileId, lease, now);
        return new SplitMoved(lease, reservation.instance(), reservation.victims());
    }

    /** Where a lease goes once its instance couldn't be used: to a one-worker instance or to a split. */
    public sealed interface LeaseRelocation permits Relocation, SplitRelocation {}

    /** Where a lease goes once the worker first chosen couldn't take its instance. */
    public sealed interface Relocation extends LeaseRelocation
            permits LeaseEnded, LeaseFailed, LeaseMoved {}

    /** Where a split's lease goes once one of the workers first chosen couldn't take its part. */
    public sealed interface SplitRelocation extends LeaseRelocation
            permits LeaseEnded, LeaseFailed, SplitMoved {}

    /** The lease had already ended: nothing to place. */
    public record LeaseEnded() implements Relocation, SplitRelocation {}

    /** No worker is left with room: the lease failed. */
    public record LeaseFailed(LeaseRecord lease) implements Relocation, SplitRelocation {}

    /** The split's lease has a new split instance, whose start is under way, and the idle instances to stop for it. */
    public record SplitMoved(
            LeaseRecord lease,
            LiveModelInstance nextInstance,
            List<LiveModelInstance> victims
    ) implements SplitRelocation {
        public SplitMoved {
            victims = List.copyOf(victims);
        }
    }

    /** The lease has a new instance, reserved at {@code nextPlacement}, whose start is under way. */
    public record LeaseMoved(
            LeaseRecord lease,
            LiveModelInstance nextInstance,
            ModelInstancePlacement nextPlacement
    ) implements Relocation {}

    /**
     * Takes reconciliation's findings, read once change {@code readAfter} had happened (see {@link #refreshFrom}): the
     * leases whose instances have gone fail. Then the instances on disabled workers end their leases and are marked
     * stopping, as the domain model asks of a disabled worker (D277); reconciliation stops them.
     */
    public Refresh refresh(
            final List<Worker> newWorkers,
            final List<ModelInstance> records,
            final long readAfter,
            final Instant now
    ) {
        synchronized (lock) {
            final var failedLeases = refreshFrom(newWorkers, records, readAfter);
            failedLeases.forEach(leaseStore::fail);
            final var leavingInstances = onDisabledWorkers();
            final List<LeaseRecord> evictedLeases = new ArrayList<>();
            leavingInstances.forEach(instance -> {
                final var lease = instance.lease();
                if (lease != null) {
                    // TODO(#424): a lease on a disabled worker ends once its chats under way have finished
                    leaseStore.evict(lease);
                    instance.detach(now);
                    evictedLeases.add(lease);
                }
                instance.setState(STOPPING);
            });
            return new Refresh(failedLeases, leavingInstances, List.copyOf(evictedLeases));
        }
    }

    /**
     * What a reconciliation's refresh changed: the leases that failed because their instances have gone, the instances on
     * disabled workers, now stopping, and the leases they ended.
     */
    public record Refresh(
            List<LeaseRecord> failedLeases,
            List<LiveModelInstance> leavingInstances,
            List<LeaseRecord> evictedLeases
    ) {}
}
