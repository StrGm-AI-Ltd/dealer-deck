package com.strgmai.deck.local.client.exception;

/** The worker's program didn't accept the key it was called with ({@code 401}). */
public class WorkerKeyRejectedException extends WorkerResponseException {
    public WorkerKeyRejectedException(final int status, final String body) {
        super(status, body);
    }
}
