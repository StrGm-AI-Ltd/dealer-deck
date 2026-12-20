package com.strgmai.deck.local.client.exception;

/**
 * The worker's program refused a main instance because the model's files aren't on its disk ({@code 409}, code
 * {@code model_files_missing}): the worker's state conflicts, not the request, and a copy of the files lifts it.
 */
public class ModelFilesMissingResponseException extends WorkerResponseException {
    // TODO(#447): a type of its own for the reason
    private final String reason;

    public ModelFilesMissingResponseException(
            final int status,
            final String body,
            final String reason
    ) {
        super(status, body);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
