package com.strgmai.deck.local.client.exception;

/**
 * The worker's program refused a main instance because the model's files aren't on its disk ({@code 400}, code
 * {@code model_files_missing}): unlike its other rejections, one that a copy of the files lifts.
 */
public class ModelFilesMissingResponseException extends WorkerRequestRejectedException {
    public ModelFilesMissingResponseException(
            final int status,
            final String body,
            final String reason
    ) {
        super(status, body, reason);
    }
}
