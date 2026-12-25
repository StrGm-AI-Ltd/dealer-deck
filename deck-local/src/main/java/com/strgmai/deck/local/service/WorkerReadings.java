package com.strgmai.deck.local.service;

import static java.time.Instant.now;
import static java.util.Optional.empty;

import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.service.capacity.LocalCapacity;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads workers' readings and their models' files into the server's view (D408, D419, D426). A reading holds a
 * worker's real free memory, its engines, its configuration revision and its link's state (D421, D429). Placement
 * counts each worker's last reading, and a worker that gives none gets nothing placed on it until it does (D411). A
 * change of a worker's revision ends its refusals.
 */
final class WorkerReadings {
    private static final Logger log = LoggerFactory.getLogger(WorkerReadings.class);

    private final LocalCapacity capacity;
    private final WorkerPrograms workerPrograms;
    /** The workers whose last reading of their free memory failed, so each move between giving one and not is logged once. */
    private final Set<WorkerId> workersWithoutReading = ConcurrentHashMap.newKeySet();

    WorkerReadings(final LocalCapacity capacity, final WorkerPrograms workerPrograms) {
        this.capacity = capacity;
        this.workerPrograms = workerPrograms;
    }

    /**
     * Reads {@code worker}'s reading and its models' files into the server's view, and returns them (D408, D419, D429).
     * A worker that gives no reading of its status or its models is forgotten. It gets nothing placed on it until it
     * gives one (D411). That, and its return, are logged once each way.
     */
    Optional<WorkerReport> read(final Worker worker) {
        // the time DECK asks, so that a link_down answer to a start sent after it stands (D429)
        final var askedAt = now();
        try {
            final var reading = workerPrograms.reading(worker);
            final var modelFiles = workerPrograms.modelFiles(worker);
            final var freeMemory = reading.freeMemory();
            capacity.reportReading(worker.id(), reading, modelFiles, askedAt);
            if (workersWithoutReading.remove(worker.id())) {
                log.info(
                        "Worker {} gives a reading of its free memory and its models again",
                        worker.name()
                );
            }
            log.debug("Worker {} has {} bytes free", worker.name(), freeMemory);
            return Optional.of(new WorkerReport(reading, modelFiles));
        } catch (WorkerUnavailableException exception) {
            capacity.forgetReading(worker.id(), now());
            if (workersWithoutReading.add(worker.id())) {
                log.warn(
                        "Worker {} gives no reading of its free memory or its models, "
                                + "so DECK starts nothing there until it does: {}",
                        worker.name(),
                        exception.getMessage(),
                        exception
                );
            } else {
                log.debug(
                        "Worker {} still gives no reading of its free memory or its models",
                        worker.name()
                );
            }
            return empty();
        }
    }
}
