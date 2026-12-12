package com.strgmai.deck.local.client.exception;

/**
 * The worker runs no inference server for the model instance a call names ({@code 404}): it never started one, or it's
 * gone.
 */
public class UnknownInferenceServerException extends WorkerResponseException {
    public UnknownInferenceServerException(final int status, final String body) {
        super(status, body);
    }
}
