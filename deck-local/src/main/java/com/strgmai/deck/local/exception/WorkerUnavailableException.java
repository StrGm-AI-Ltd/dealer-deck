package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program couldn't do what the LOCAL server asked: it was unreachable or slow to answer, refused the call, or
 * answered outside worker.yaml; or the worker's key couldn't be read.
 */
public class WorkerUnavailableException extends RuntimeException {
    public WorkerUnavailableException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super("Worker " + workerName + " is unavailable: " + reason, cause);
    }
}
