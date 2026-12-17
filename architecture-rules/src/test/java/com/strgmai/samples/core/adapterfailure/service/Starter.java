package com.strgmai.samples.core.adapterfailure.service;

import com.strgmai.samples.core.adapterfailure.client.exception.WorkerDownException;

/** Breaks the rule: a service sees an adapter's own failure, which the adapter should translate. */
public final class Starter {
    public void start() {
        throw new WorkerDownException("board-1");
    }
}
