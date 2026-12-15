package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/** A worker's program refused the key DECK read from the worker's key file: asking again with it won't help. */
public class WorkerKeyRefusedException extends WorkerUnavailableException {
    public WorkerKeyRefusedException(final WorkerName workerName, final Throwable cause) {
        super(workerName, "it refused DECK's key", cause);
    }
}
