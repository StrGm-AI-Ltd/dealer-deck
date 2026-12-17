package com.strgmai.deck.local.exception;

import com.strgmai.types.ModelInstanceId;

/** A model instance's inference server didn't come up: it failed, went away, or took longer than the load timeout. */
public class ModelInstanceStartFailedException extends RuntimeException {
    public ModelInstanceStartFailedException(
            final ModelInstanceId instanceId,
            final String reason
    ) {
        super("Instance %s didn't start: %s".formatted(instanceId, reason));
    }
}
