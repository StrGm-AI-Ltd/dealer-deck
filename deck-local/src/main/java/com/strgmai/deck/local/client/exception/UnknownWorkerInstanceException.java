package com.strgmai.deck.local.client.exception;

/** The worker doesn't run the instance a call names ({@code 404}): it never started it, or it's gone. */
public class UnknownWorkerInstanceException extends WorkerResponseException {
    public UnknownWorkerInstanceException(final int status, final String body) {
        super(status, body);
    }
}
