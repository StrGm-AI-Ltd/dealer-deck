package com.strgmai.deck.local.client.exception;

/**
 * The worker's program has nothing at the path a call asked for ({@code 404}), for {@code reason}, its error's message.
 * What that means depends on the call, so the caller decides: for a call that names a model instance, worker.yaml's
 * answer when the worker runs no inference server for it; for any other, a program without that endpoint, such as one
 * older than DECK.
 */
public class WorkerResourceNotFoundException extends WorkerResponseException {
    private final String reason;

    public WorkerResourceNotFoundException(final int status, final String body, final String reason) {
        super(status, body);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
