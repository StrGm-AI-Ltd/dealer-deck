package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;

import com.strgmai.deck.model.WorkerId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * One start at a time on each worker (D411): a start waits for its worker's turn, so the worker's reading of its free
 * memory, taken in the turn, counts every instance started there before it. Each worker's turn is a fair semaphore, so
 * starts take their turns in the order they asked for them. Thread-safe.
 */
final class StartTurns {
    private final Map<WorkerId, Semaphore> turns = new ConcurrentHashMap<>();

    /** A worker's turn, which its holder gives back by closing it. */
    interface Turn extends AutoCloseable {
        @Override
        void close();
    }

    /** Waits for {@code workerId}'s turn. An interrupt ends the wait, with the interrupt restored, and throws. */
    Turn awaitTurn(final WorkerId workerId) {
        final var turn = turns.computeIfAbsent(workerId, id -> new Semaphore(1, true));
        try {
            turn.acquire();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for worker " + workerId + "'s turn", exception);
        }
        return turn::release;
    }
}
