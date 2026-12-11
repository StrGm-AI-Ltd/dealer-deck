package com.strgmai.worker.exception;

import com.strgmai.types.InstanceId;

/** No such instance on this worker, or it has stopped. */
public class UnknownInstanceException extends RuntimeException {
    public UnknownInstanceException(final InstanceId instanceId) {
        super("Unknown instance: " + instanceId);
    }
}
