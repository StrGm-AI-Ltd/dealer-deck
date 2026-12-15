package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program refused to start an inference server as asked, for {@code reason}: say its configuration has no
 * such model, or allows it less context than the profile's. Asking again won't help until its configuration or the
 * profile changes.
 */
public class InferenceServerStartRefusedException extends WorkerUnavailableException {
    private final String reason;

    public InferenceServerStartRefusedException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super(workerName, "it refused the start: " + reason, cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
