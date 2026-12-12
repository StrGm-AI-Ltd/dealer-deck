package com.strgmai.deck.local.client.exception;

/**
 * A worker's program couldn't be reached, or didn't answer in time. For a start or a stop, whether it acted is unknown:
 * the request may have arrived before the answer was lost.
 */
public class WorkerConnectionException extends RuntimeException {
    public WorkerConnectionException(final String baseUrl, final Throwable cause) {
        super("Worker program at " + baseUrl + " unreachable, or it didn't answer in time", cause);
    }
}
