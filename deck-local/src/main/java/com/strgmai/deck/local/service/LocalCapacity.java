package com.strgmai.deck.local.service;

import static java.util.Comparator.comparing;

import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ProfileId;
import com.strgmai.types.Share;
import com.strgmai.worker.api.model.InstanceRole;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The LOCAL server's view of its workers and the instances on them, and where a new instance goes (the domain model's
 * "Choosing workers for a lease", without splits in v0.6: #171). Not thread-safe: the server's lock guards it. It never
 * reads the database or calls a worker, so a decision and the reservation it makes happen together.
 */
final class LocalCapacity {
    private List<Worker> workers = List.of();
    private final List<LiveModelInstance> instances = new ArrayList<>();

    List<Worker> workers() {
        return workers;
    }

    List<LiveModelInstance> instances() {
        return List.copyOf(instances);
    }

    /**
     * Takes the workers and the live instances' records as reconciliation left them. Instances under way are kept as the
     * server knows them, and known ones keep their leases. Returns the leases whose instances have gone.
     */
    List<LeaseRecord> replace(final List<Worker> newWorkers, final List<ModelInstance> records) {
        workers = List.copyOf(newWorkers);
        final Map<ModelInstanceId, ModelInstance> recordsById = records.stream()
                .collect(Collectors.toMap(ModelInstance::id, Function.identity()));
        final var gone = instances.stream()
                .filter(instance -> !instance.isBusy() && recordOf(instance, recordsById).isEmpty())
                .toList();
        instances.removeAll(gone);
        instances.stream()
                .filter(instance -> !instance.isBusy())
                .forEach(instance -> recordOf(instance, recordsById).ifPresent(record -> instance.catchUpWith(record.state())));
        final var knownIds = instances.stream()
                .flatMap(instance -> Optional.ofNullable(instance.id()).stream())
                .collect(Collectors.toSet());
        records.stream()
                .filter(record -> !knownIds.contains(record.id()))
                .map(LiveModelInstance::fromRecord)
                .forEach(instances::add);
        return gone.stream()
                .flatMap(instance -> Optional.ofNullable(instance.lease()).stream())
                .toList();
    }

    /** {@code instance}'s record among {@code recordsById}: none for a new instance not yet planned, or one that's gone. */
    private static Optional<ModelInstance> recordOf(
            final LiveModelInstance instance,
            final Map<ModelInstanceId, ModelInstance> recordsById
    ) {
        return Optional.ofNullable(instance.id())
                .map(recordsById::get);
    }

    /** A free instance of {@code profileId} for a new lease: the one unused longest. */
    Optional<LiveModelInstance> freeInstanceOf(final ProfileId profileId) {
        return instances.stream()
                .filter(instance -> instance.profileId().equals(profileId) && instance.isFree())
                .min(comparing(LiveModelInstance::lastUsedAt));
    }

    /**
     * Where a new instance that needs {@code needs} goes: the first active worker running its engine with that much
     * memory free; otherwise the first on which stopping idle instances, the one unused longest first, would free it.
     */
    Optional<Placement> placementFor(final LocalProfileNeeds needs) {
        final var candidates = workers.stream()
                .filter(worker -> worker.runs(needs.engine()) && worker.memoryBytes() >= needs.memoryBytes())
                .toList();
        final var withRoom = candidates.stream()
                .filter(worker -> worker.memoryBytes() - usedMemory(worker.id()) >= needs.memoryBytes())
                .findFirst();
        if (withRoom.isPresent()) {
            return Optional.of(new Placement(withRoom.get(), List.of()));
        }
        return candidates.stream()
                .filter(worker -> worker.memoryBytes() - heldMemory(worker.id()) >= needs.memoryBytes())
                .findFirst()
                .map(worker -> new Placement(worker, victimsOn(worker, needs.memoryBytes())));
    }

    /** The idle instances on {@code worker} to stop, the one unused longest first, until it has {@code memoryBytes} free. */
    private List<LiveModelInstance> victimsOn(final Worker worker, final long memoryBytes) {
        final var idleOnWorker = instances.stream()
                .filter(instance -> instance.isIdle() && instance.memoryOn(worker.id()) > 0)
                .sorted(comparing(LiveModelInstance::lastUsedAt))
                .toList();
        final List<LiveModelInstance> victims = new ArrayList<>();
        long freeMemory = worker.memoryBytes() - usedMemory(worker.id());
        for (final var idle : idleOnWorker) {
            if (freeMemory >= memoryBytes) {
                break;
            }
            victims.add(idle);
            freeMemory += idle.memoryOn(worker.id());
        }
        return victims;
    }

    /** The memory the live instances take on {@code workerId}. */
    private long usedMemory(final WorkerId workerId) {
        return instances.stream()
                .mapToLong(instance -> instance.memoryOn(workerId))
                .sum();
    }

    /** The memory on {@code workerId} that leases and work under way hold, which stopping idle instances can't free. */
    private long heldMemory(final WorkerId workerId) {
        return instances.stream()
                .filter(LiveModelInstance::holdsMemory)
                .mapToLong(instance -> instance.memoryOn(workerId))
                .sum();
    }

    /** The leases on the instances of the workers that run {@code needs}'s engine: the ones that ending would make room. */
    List<LeaseId> leasesInTheWay(final LocalProfileNeeds needs) {
        final Set<WorkerId> workerIds = workers.stream()
                .filter(worker -> worker.runs(needs.engine()))
                .map(Worker::id)
                .collect(Collectors.toSet());
        return instances.stream()
                .filter(instance -> workerIds.stream().anyMatch(workerId -> instance.memoryOn(workerId) > 0))
                .flatMap(instance -> Optional.ofNullable(instance.lease()).stream())
                .map(LeaseRecord::id)
                .toList();
    }

    /**
     * Reserves {@code placement} for a new instance of {@code profileId} for {@code lease}, needing {@code memoryBytes}: its
     * victims are marked stopping, and every one is busy until its work is done.
     */
    LiveModelInstance reserve(
            final Placement placement,
            final ProfileId profileId,
            final long memoryBytes,
            final LeaseRecord lease,
            final Instant now
    ) {
        placement.victims().forEach(victim -> {
            victim.setState(ModelInstanceState.STOPPING);
            victim.startWork();
        });
        final var instance = LiveModelInstance.planned(profileId, new ModelInstancePart(placement.worker().id(), InstanceRole.MAIN, memoryBytes, Share.WHOLE),
                lease, now);
        instances.add(instance);
        return instance;
    }

    void remove(final LiveModelInstance instance) {
        instances.remove(instance);
    }

    /** The instance {@code leaseId} uses, if any. */
    Optional<LiveModelInstance> instanceLeasedBy(final LeaseId leaseId) {
        return instances.stream()
                .filter(instance -> instance.isLeasedBy(leaseId))
                .findFirst();
    }

    /** The ids of the instances with a start or a stop under way, which reconciliation leaves alone. */
    Set<ModelInstanceId> busyIds() {
        return instances.stream()
                .filter(LiveModelInstance::isBusy)
                .flatMap(instance -> Optional.ofNullable(instance.id()).stream())
                .collect(Collectors.toSet());
    }

    /** Whether an instance of {@code profileId} is running: its profile is loaded. */
    boolean isLoaded(final ProfileId profileId) {
        return instances.stream()
                .anyMatch(instance -> instance.profileId().equals(profileId) && instance.state() == ModelInstanceState.RUNNING);
    }
}
