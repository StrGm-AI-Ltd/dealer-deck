package com.strgmai.deck.local.exception;

import com.strgmai.types.ModelInstanceId;

/** A model instance's inference server didn't come up: it failed, went away, or took longer than the load timeout. */
public class InstanceStartFailedException extends RuntimeException {
    public InstanceStartFailedException(final ModelInstanceId instanceId, final String reason) {
        super("Instance " + instanceId + " didn't start: " + reason);
    }
}
