package com.strgmai.deck.local.client.exception;

/** A worker's program couldn't be reached, or the connection to it failed. */
public class WorkerConnectionException extends RuntimeException {
    public WorkerConnectionException(final String baseUrl, final Throwable cause) {
        super("Worker program at " + baseUrl + " unreachable", cause);
    }
}
