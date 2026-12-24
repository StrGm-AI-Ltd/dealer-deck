package com.strgmai.deck.local.exception;

import com.strgmai.deck.model.WorkerName;

/**
 * A worker's program refused a part of a split because its link is down, for {@code reason} (D429). The worker
 * answered, so it isn't unavailable. Unlike {@link InferenceServerStartRefusedException}, it isn't refused the
 * profile: once its link is up, the same start succeeds. Its next reading says when.
 */
public class LinkDownException extends RuntimeException {
    // TODO(#447): a type of its own for the reason
    private final String reason;

    public LinkDownException(
            final WorkerName workerName,
            final String reason,
            final Throwable cause
    ) {
        super("Worker %s's link is down: %s".formatted(workerName, reason), cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
