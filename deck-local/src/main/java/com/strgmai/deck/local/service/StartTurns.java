package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;

import com.strgmai.deck.model.WorkerId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * One start at a time on each worker (D411): a start runs in its worker's turn, so the worker's reading of its free
 * memory, taken in the turn, counts every instance started there before it. Each worker's turn is a fair semaphore, so
 * starts take their turns in the order they asked for them. Thread-safe.
 */
final class StartTurns {
    private final Map<WorkerId, Semaphore> turns = new ConcurrentHashMap<>();

    /**
     * Runs {@code start} in {@code workerId}'s turn, and returns what it returns: it waits for the turn, holds it while
     * {@code start} runs, and gives it to the next start waiting there once {@code start} ends, however it ends. A wait
     * that's interrupted runs nothing, and throws, with the interrupt restored.
     */
    <T> T runInTurn(final WorkerId workerId, final Supplier<T> start) {
        final var turn = turns.computeIfAbsent(workerId, id -> new Semaphore(1, true));
        try {
            turn.acquire();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for worker " + workerId + "'s turn", exception);
        }
        // a Semaphore isn't AutoCloseable: its permit goes back in finally, as a Lock's does
        try {
            return start.get();
        } finally {
            turn.release();
        }
    }
}
