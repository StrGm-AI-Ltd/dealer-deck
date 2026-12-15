package com.strgmai.deck.repository;

import com.strgmai.deck.model.Worker;
import java.util.List;

/** The LOCAL server's workers and the engines each runs, which the deployment's own migrations insert. */
public interface WorkerRepository {
    /**
     * Every worker, active or disabled, by name, with its engines: DECK asks each one's program what it runs, and stops
     * what it doesn't know, on a disabled worker too.
     */
    List<Worker> workers();
}
