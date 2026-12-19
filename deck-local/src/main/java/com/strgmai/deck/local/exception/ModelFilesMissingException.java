package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program refused a main part, or a model on one worker, because the model's files aren't on its disk (#460),
 * for {@code reason}. Unlike {@link InferenceServerStartRefusedException}, the worker isn't refused the profile: once the
 * files are there, the same start succeeds.
 */
public class ModelFilesMissingException extends WorkerUnavailableException {
    private final String reason;

    public ModelFilesMissingException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super(workerName, "it doesn't hold the model's files: " + reason, cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
