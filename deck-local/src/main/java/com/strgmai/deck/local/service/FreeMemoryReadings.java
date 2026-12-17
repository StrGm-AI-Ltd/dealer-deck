package com.strgmai.deck.local.service;

import static java.util.Optional.empty;

import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.FreeMemoryBytes;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads workers' real free memory into the server's view (D408): placement counts each worker's last reading, and a
 * worker that gives none gets nothing placed on it until it does (D411).
 */
final class FreeMemoryReadings {
    private static final Logger log = LoggerFactory.getLogger(FreeMemoryReadings.class);

    /** The server's lock, which guards {@link #capacity}. */
    private final Object lock;
    private final LocalCapacity capacity;
    private final WorkerPrograms workerPrograms;
    /** The workers whose last reading of their free memory failed, so each move between giving one and not is logged once. */
    private final Set<WorkerId> workersWithoutReading = ConcurrentHashMap.newKeySet();

    FreeMemoryReadings(final Object lock, final LocalCapacity capacity, final WorkerPrograms workerPrograms) {
        this.lock = lock;
        this.capacity = capacity;
        this.workerPrograms = workerPrograms;
    }

    /**
     * Reads {@code worker}'s real free memory into the server's view, and returns it (D408). A worker that gives no
     * reading is forgotten, so it gets nothing placed on it until it gives one (D411); that, and its return, are logged
     * once each way.
     */
    Optional<FreeMemoryBytes> read(final Worker worker) {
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
            return empty();
        }
    }
}
