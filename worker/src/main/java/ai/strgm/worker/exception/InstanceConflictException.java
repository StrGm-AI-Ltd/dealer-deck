package ai.strgm.worker.exception;

import ai.strgm.types.InstanceId;

/** An instance with this id exists, but was started differently. */
public class InstanceConflictException extends RuntimeException {
    public InstanceConflictException(final InstanceId instanceId) {
        super("Instance " + instanceId + " was started differently");
    }
}
