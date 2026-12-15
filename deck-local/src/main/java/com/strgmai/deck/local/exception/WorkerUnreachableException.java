package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program couldn't be reached, or didn't answer in time: a fault that may pass. Whether it did what it was
 * asked is unknown, so only a call that's safe to repeat, such as a start, may be asked again.
 */
public class WorkerUnreachableException extends WorkerUnavailableException {
    public WorkerUnreachableException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super(workerName, reason, cause);
    }
}
