package com.strgmai.samples.core.adapterfailure.client.exception;

/** An adapter's own failure. */
public class WorkerDownException extends RuntimeException {
    public WorkerDownException(final String message) {
        super(message);
    }
}
