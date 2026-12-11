package com.strgmai.worker.exception;

import com.strgmai.types.ModelInstanceId;

/** An instance with this id exists, but was started differently. */
public class InstanceConflictException extends RuntimeException {
    public InstanceConflictException(final ModelInstanceId instanceId) {
        super("Instance " + instanceId + " was started differently");
    }
}
