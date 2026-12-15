package com.strgmai.deck.local.service;

import static com.strgmai.deck.local.service.LiveModelInstance.fromRecord;
import static com.strgmai.deck.local.service.LiveModelInstance.planned;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.util.Uuids.uuidV7;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.lang.Math.min;
import static java.util.Comparator.comparing;
import static java.util.Comparator.comparingInt;
import static java.util.Comparator.comparingLong;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.LeaseId;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The LOCAL server's view of its workers and the instances on them, and where a new instance goes (the domain model's
 * "Choosing workers for a lease", without splits in v0.6: #171). Not thread-safe: the server's lock guards it. It never
 * reads the database or calls a worker, so a decision and the reservation it makes happen together.
 * <p>
 * A worker's memory is free, idle or taken: an idle instance (no lease, nothing under way, starting or running) is the
 * only kind that may be stopped to make room. Any other holds its memory, including one left stopping, which keeps it
 * until reconciliation finds it gone.
 */
final class LocalCapacity {
    private static final Logger log = LoggerFactory.getLogger(LocalCapacity.class);

    /** A running instance before one still loading: false sorts before true. */
    private static final Comparator<LiveModelInstance> LOADED_FIRST =
            comparing(instance -> instance.state() != RUNNING);
    /** The states of an instance whose memory isn't all in use yet, so a worker's report may not count it. */
    private static final Set<ModelInstanceState> LOADING_STATES = Set.of(PLANNED, STARTING);

    private final ChangeCounter changeCounter = new ChangeCounter();
    private List<Worker> workers = List.of();
    private final List<LiveModelInstance> modelInstances = new ArrayList<>();
    /** The change at which each instance removed lately went: records read before then don't bring it back. */
    private final Map<ModelInstanceId, Long> removedAt = new HashMap<>();
    /** For each worker, the profiles it refused to start, which aren't placed on it again while the server runs (#410). */
    private final Map<WorkerId, Set<ModelProfileId>> refusedProfiles = new HashMap<>();
    /** Each worker's real free memory, as its program last reported it (D408). */
    private final Map<WorkerId, Long> reportedFreeMemory = new HashMap<>();

    List<Worker> workers() {
        return workers;
    }

    List<LiveModelInstance> modelInstances() {
        return List.copyOf(modelInstances);
    }

    /** The number of the latest change to this view, which reconciliation notes before it reads the records. */
    long lastChange() {
        return changeCounter.last();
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
        workers = List.copyOf(newWorkers);
        final Map<ModelInstanceId, ModelInstance> recordsById = records.stream()
                .collect(toMap(ModelInstance::id, Function.identity()));
        final List<LiveModelInstance> goneInstances = new ArrayList<>();
        modelInstances.stream()
                .filter(instance -> !instance.isBusy())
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

    /**
     * A free instance of {@code profileId} for a new lease of {@code sessionRef}, on active workers only: the one the
     * session used last, whose cache may still hold its prompt; otherwise a running one before one still loading (D270: a
     * model already loaded first), then the one unused longest.
     */
    Optional<LiveModelInstance> freeInstanceOf(final ModelProfileId profileId, final SessionRef sessionRef) {
        final var freeInstances = modelInstances.stream()
                .filter(instance -> instance.profileId().equals(profileId) && instance.isFree() && isOnActiveWorkers(instance))
                .toList();
        return freeInstances.stream()
                .filter(instance -> instance.wasLastUsedBy(sessionRef))
                .max(comparing(LiveModelInstance::lastUsedAt))
                .or(() -> freeInstances.stream()
                        .min(LOADED_FIRST.thenComparing(LiveModelInstance::lastUsedAt)));
    }

    /** Whether every worker {@code instance} has a part on is active: one on a disabled worker takes no new lease. */
    private boolean isOnActiveWorkers(final LiveModelInstance instance) {
        return instance.parts().stream()
                .allMatch(part -> worker(part.workerId())
                        .map(worker -> worker.state() == ACTIVE)
                        .orElse(false));
    }

    /** The worker {@code instance}'s MAIN part is on, which answers its requests. */
    Worker mainWorkerOf(final LiveModelInstance instance) {
        return worker(instance.mainWorkerId())
                .orElseThrow(() -> new IllegalStateException(
                        "Instance " + instance.id() + " is on worker " + instance.mainWorkerId()
                                + ", which DECK doesn't know"
                ));
    }

    private Optional<Worker> worker(final WorkerId workerId) {
        return workers.stream()
                .filter(worker -> worker.id().equals(workerId))
                .findFirst();
    }

    /** The instances on a disabled worker with nothing under way that can still serve, which reconciliation stops. */
    List<LiveModelInstance> onDisabledWorkers() {
        return modelInstances.stream()
                .filter(instance -> !instance.isBusy() && instance.state().canServe() && !isOnActiveWorkers(instance))
                .toList();
    }

    /** Whether some worker could hold an instance that needs {@code needs} on its own, whether or not it refused one. */
    boolean fitsOneWorker(final LocalProfileNeeds needs) {
        return workers.stream()
                .anyMatch(worker -> worker.couldHold(needs));
    }

    /** Whether some worker could hold an instance of {@code profileId}, which needs {@code needs}: it has a candidate. */
    boolean hasCandidateFor(final ModelProfileId profileId, final LocalProfileNeeds needs) {
        return !candidatesFor(profileId, needs).isEmpty();
    }

    /** {@code worker} refused to start an instance of {@code profileId}: it isn't a candidate for it any more. */
    void refuse(final WorkerId workerId, final ModelProfileId profileId) {
        refusedProfiles.computeIfAbsent(workerId, id -> new HashSet<>())
                .add(profileId);
    }

    /**
     * The workers that could ever hold an instance of {@code profileId}, which needs {@code needs}: active, running its
     * engine, large enough, and not one that refused to start it.
     */
    private List<Worker> candidatesFor(final ModelProfileId profileId, final LocalProfileNeeds needs) {
        return workers.stream()
                .filter(worker -> worker.couldHold(needs) && !refusedProfilesOf(worker).contains(profileId))
                .toList();
    }

    private Set<ModelProfileId> refusedProfilesOf(final Worker worker) {
        return refusedProfiles.getOrDefault(worker.id(), Set.of());
    }

    /**
     * Where a new instance of {@code profileId}, which needs {@code needs}, goes: the candidate worker with that much memory
     * free and the fewest instances; otherwise the one with the fewest instances on which stopping idle instances, the one
     * unused longest first, would free it.
     */
    // TODO(#171): a model too big for one worker goes on as few workers as can hold it
    Optional<ModelInstancePlacement> placementFor(
            final ModelProfileId profileId,
            final LocalProfileNeeds needs
    ) {
        final var candidates = candidatesFor(profileId, needs).stream()
                .sorted(comparingLong(this::instanceCountOn))
                .toList();
        final var workerWithRoom = candidates.stream()
                .filter(worker -> freeMemoryOn(worker) >= needs.memoryBytes().value())
                .findFirst();
        if (workerWithRoom.isPresent()) {
            return Optional.of(new ModelInstancePlacement(workerWithRoom.get(), List.of()));
        }
        return candidates.stream()
                .flatMap(worker -> placementMakingRoomOn(worker, needs.memoryBytes()).stream())
                .findFirst();
    }

    private Optional<ModelInstancePlacement> placementMakingRoomOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        return victimsOn(worker, neededMemory)
                .map(victims -> new ModelInstancePlacement(worker, victims));
    }

    /**
     * The idle instances on {@code worker} to stop, the one unused longest first, for it to have
     * {@code neededMemory} free; none if stopping all of them wouldn't be enough.
     */
    private Optional<List<LiveModelInstance>> victimsOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        final var idleOnWorker = modelInstances.stream()
                .filter(instance -> instance.isIdle() && instance.memoryOn(worker.id()) > 0)
                .sorted(comparing(LiveModelInstance::lastUsedAt))
                .toList();
        final List<LiveModelInstance> victims = new ArrayList<>();
        long freeMemory = freeMemoryOn(worker);
        for (final var idleInstance : idleOnWorker) {
            if (freeMemory >= neededMemory.value()) {
                break;
            }
            victims.add(idleInstance);
            freeMemory += idleInstance.memoryOn(worker.id());
        }
        return freeMemory >= neededMemory.value()
                ? Optional.of(List.copyOf(victims))
                : Optional.empty();
    }

    /** How many instances have a part on {@code worker}: its models in use. */
    private long instanceCountOn(final Worker worker) {
        return modelInstances.stream()
                .filter(instance -> instance.memoryOn(worker.id()) > 0)
                .count();
    }

    /**
     * {@code worker}'s memory that no instance takes: by DECK's plan, and no more than its program last reported really
     * free, less what's loading there since, which the report may not show yet (D408). A worker that hasn't reported has
     * its plan alone.
     */
    private long freeMemoryOn(final Worker worker) {
        final long plannedFree = worker.memoryBytes().value() - modelInstances.stream()
                .mapToLong(instance -> instance.memoryOn(worker.id()))
                .sum();
        final var reportedFree = reportedFreeMemory.get(worker.id());
        return reportedFree == null
                ? plannedFree
                : min(plannedFree, reportedFree - loadingMemoryOn(worker.id()));
    }

    /** The memory on {@code workerId} of the instances not running yet: planned or starting, so not all of it in use yet. */
    private long loadingMemoryOn(final WorkerId workerId) {
        return modelInstances.stream()
                .filter(instance -> LOADING_STATES.contains(instance.state()))
                .mapToLong(instance -> instance.memoryOn(workerId))
                .sum();
    }

    /** {@code workerId}'s program reports {@code freeMemory} really free now (D408). */
    void reportFreeMemory(final WorkerId workerId, final MemoryBytes freeMemory) {
        reportedFreeMemory.put(workerId, freeMemory.value());
    }

    /**
     * Whether {@code workerId} really has room for everything loading on it, by its latest report: false if the instances
     * planned or starting there need more than it reported free (D408). One that hasn't reported has room.
     */
    boolean hasRealRoomOn(final WorkerId workerId) {
        final var reportedFree = reportedFreeMemory.get(workerId);
        return reportedFree == null || reportedFree >= loadingMemoryOn(workerId);
    }

    /** {@code worker}'s memory that idle instances take, which stopping them would free. */
    private long idleMemoryOn(final Worker worker) {
        return modelInstances.stream()
                .filter(LiveModelInstance::isIdle)
                .mapToLong(instance -> instance.memoryOn(worker.id()))
                .sum();
    }

    /**
     * The leases whose end would make room for an instance of {@code profileId}, which needs {@code needs}: the fewest on
     * one candidate worker, the largest first, which with its free memory and idle instances would then free enough. None
     * if no worker can make room that way. An ended lease's instance goes on running, idle, so the next attempt can stop
     * it; one still loading can't be, so its lease isn't named.
     */
    // TODO(#172): DECK ends the leases DEALER allows itself, as few as it can, instead of naming them
    List<LeaseId> leasesInTheWay(final ModelProfileId profileId, final LocalProfileNeeds needs) {
        return candidatesFor(profileId, needs).stream()
                .flatMap(worker -> leasesToEndOn(worker, needs.memoryBytes()).stream())
                .min(comparingInt(List::size))
                .orElse(List.of());
    }

    private Optional<List<LeaseId>> leasesToEndOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        final var leasedOnWorker = modelInstances.stream()
                .filter(instance -> instance.lease() != null && !instance.isBusy() && instance.memoryOn(worker.id()) > 0)
                .sorted(comparingLong((LiveModelInstance instance) -> instance.memoryOn(worker.id())).reversed())
                .toList();
        final List<LeaseId> leaseIds = new ArrayList<>();
        long freeMemory = freeMemoryOn(worker) + idleMemoryOn(worker);
        for (final var leasedInstance : leasedOnWorker) {
            if (freeMemory >= neededMemory.value()) {
                break;
            }
            final var lease = requireNonNull(leasedInstance.lease(), "only instances with a lease");
            leaseIds.add(lease.id());
            freeMemory += leasedInstance.memoryOn(worker.id());
        }
        return freeMemory >= neededMemory.value()
                ? Optional.of(List.copyOf(leaseIds))
                : Optional.empty();
    }

    /**
     * Reserves {@code placement} for a new instance of {@code profileId} for {@code lease}, which needs
     * {@code neededMemory}, with an id chosen now: its victims are marked stopping, and every one is busy until its
     * work is done.
     */
    LiveModelInstance reserve(
            final ModelInstancePlacement placement,
            final ModelProfileId profileId,
            final MemoryBytes neededMemory,
            final LeaseRecord lease,
            final Instant now
    ) {
        placement.victims().forEach(victim -> {
            victim.setState(STOPPING);
            victim.startWork();
        });
        final var instance = planned(
                changeCounter,
                new ModelInstanceId(uuidV7(now)),
                profileId,
                new ModelInstancePart(placement.worker().id(), MAIN, neededMemory, Share.WHOLE),
                lease,
                now
        );
        modelInstances.add(instance);
        return instance;
    }

    /** Takes {@code instance} out of the view, once nothing of it is left on its workers. */
    void remove(final LiveModelInstance instance) {
        modelInstances.remove(instance);
        removedAt.put(instance.id(), changeCounter.next());
    }

    /** The instance {@code leaseId} uses, if any. */
    Optional<LiveModelInstance> instanceLeasedBy(final LeaseId leaseId) {
        return modelInstances.stream()
                .filter(instance -> instance.isLeasedBy(leaseId))
                .findFirst();
    }

    /** The ids of the instances with a start or a stop under way, which reconciliation leaves alone. */
    Set<ModelInstanceId> busyIds() {
        return modelInstances.stream()
                .filter(LiveModelInstance::isBusy)
                .map(LiveModelInstance::id)
                .collect(toSet());
    }

    /** Whether an instance of {@code profileId} is running: its profile is loaded. */
    boolean isLoaded(final ModelProfileId profileId) {
        return modelInstances.stream()
                .anyMatch(instance -> instance.profileId().equals(profileId) && instance.state() == RUNNING);
    }
}
