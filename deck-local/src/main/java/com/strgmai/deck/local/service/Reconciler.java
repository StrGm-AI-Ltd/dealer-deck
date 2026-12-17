package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.local.service.ModelInstanceLifecycle.FAILED_LEASE_STATE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.deck.service.WorkerRepository;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reconciliation, at startup before the server serves and then on a timer: compares DECK's records with what each worker
 * runs, stops what DECK doesn't know, records what has started, failed or gone, fails the leases whose instances have
 * gone, and takes instances off disabled workers. It leaves an instance with an operation under way to that operation.
 */
final class Reconciler {
    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);

    /** The server's lock, which guards the leases, {@link #capacity} and every live instance. */
    private final Object lock;
    private final LocalCapacity capacity;
    private final WorkerRepository workerRepository;
    private final ModelInstanceRepository modelInstanceRepository;
    private final WorkerPrograms workerPrograms;
    private final FreeMemoryReadings freeMemoryReadings;
    private final ModelInstanceLifecycle lifecycle;
    /** The workers that didn't answer at their last reconciliation, so each move between answering and not is logged once. */
    private final Set<WorkerId> unansweringWorkers = ConcurrentHashMap.newKeySet();
    /** The workers already warned about for running no engine: reconciliation reads them every interval. */
    private final Set<WorkerId> workersWarnedWithoutEngine = ConcurrentHashMap.newKeySet();

    Reconciler(
            final Object lock,
            final LocalCapacity capacity,
            final WorkerRepository workerRepository,
            final ModelInstanceRepository modelInstanceRepository,
            final WorkerPrograms workerPrograms,
            final FreeMemoryReadings freeMemoryReadings,
            final ModelInstanceLifecycle lifecycle
    ) {
        this.lock = lock;
        this.capacity = capacity;
        this.workerRepository = workerRepository;
        this.modelInstanceRepository = modelInstanceRepository;
        this.workerPrograms = workerPrograms;
        this.freeMemoryReadings = freeMemoryReadings;
        this.lifecycle = lifecycle;
    }

    /** What a reconciliation found: how many workers answered, of how many, and how many live instances there are. */
    record Reconciliation(int answeredWorkers, int workers, int liveInstances) {}

    /**
     * Compares DECK's records with what each worker runs, then takes the result as the server's view. A worker that can't
     * answer keeps its records as they are.
     */
    Reconciliation reconcile() {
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
        leavingInstances.forEach(lifecycle::stopOnDisabledWorker);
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
        freeMemoryReadings.read(worker);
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
            lifecycle.stopAtNextChance(worker, instanceId);
            return;
        }
        if (record.state() == STOPPING) {
            // DECK is stopping it: ask again until the worker lets it go, and its end is recorded once it has gone
            if (inferenceServer.state() != InstanceState.STOPPING) {
                lifecycle.stopAtNextChance(worker, instanceId);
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
                lifecycle.stopAtNextChance(worker, instanceId);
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
}
