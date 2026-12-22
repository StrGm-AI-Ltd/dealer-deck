package com.strgmai.deck.service;

import com.strgmai.deck.model.Worker;
import java.util.List;

/** The LOCAL server's workers and the engines that each runs, which the deployment's own migrations insert. */
public interface WorkerRepository {
    /**
     * Every worker, active or disabled, by name, with its engines. DECK asks each worker's program what it runs. DECK
     * stops what it doesn't know, on a disabled worker too.
     */
    List<Worker> workers();
}
