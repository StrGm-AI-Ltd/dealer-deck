package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program refused a MAIN part because the model's files aren't on its disk (#460), for {@code reason}. The
 * worker answered, so it isn't unavailable; and unlike {@link InferenceServerStartRefusedException}, it isn't refused
 * the profile's MAIN parts: once the files are there, the same start succeeds (D422, D424).
 */
public class ModelFilesMissingException extends RuntimeException {
    // TODO(#447): a type of its own for the reason
    private final String reason;

    public ModelFilesMissingException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super("Worker %s doesn't hold the model's files: %s".formatted(workerName, reason), cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
