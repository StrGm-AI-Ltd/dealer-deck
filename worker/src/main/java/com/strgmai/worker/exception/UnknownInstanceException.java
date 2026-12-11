package com.strgmai.worker.exception;

import com.strgmai.types.ModelInstanceId;

/** No such instance on this worker, or it has stopped. */
public class UnknownInstanceException extends RuntimeException {
    public UnknownInstanceException(final ModelInstanceId instanceId) {
        super("Unknown instance: " + instanceId);
    }
}
