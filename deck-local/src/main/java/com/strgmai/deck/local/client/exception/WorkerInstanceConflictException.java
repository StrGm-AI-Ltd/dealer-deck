package com.strgmai.deck.local.client.exception;

/** The worker runs an instance with the id a start names, but started differently ({@code 409}). */
public class WorkerInstanceConflictException extends WorkerResponseException {
    public WorkerInstanceConflictException(final int status, final String body) {
        super(status, body);
    }
}
