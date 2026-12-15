package com.strgmai.deck.local.client.exception;

/** The worker's program rejected what it was asked as invalid ({@code 400}), for {@code reason}, its error's message. */
public class WorkerRequestRejectedException extends WorkerResponseException {
    private final String reason;

    public WorkerRequestRejectedException(final int status, final String body, final String reason) {
        super(status, body);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
