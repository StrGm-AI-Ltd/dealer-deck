package com.strgmai.deck.local.client.exception;

/**
 * The worker already runs an inference server for the model instance a start names, but started differently
 * ({@code 409}).
 */
public class InferenceServerConflictException extends WorkerResponseException {
    public InferenceServerConflictException(final int status, final String body) {
        super(status, body);
    }
}
