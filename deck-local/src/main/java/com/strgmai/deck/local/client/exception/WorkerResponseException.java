package com.strgmai.deck.local.client.exception;

/** A worker's program answered with an error status, and {@code body}, its error body as it sent it. */
public class WorkerResponseException extends RuntimeException {
    private final int status;
    private final String body;

    public WorkerResponseException(final int status, final String body) {
        super("Worker program error " + status);
        this.status = status;
        this.body = body;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }
}
