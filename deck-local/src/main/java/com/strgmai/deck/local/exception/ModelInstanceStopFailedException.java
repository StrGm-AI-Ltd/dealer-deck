package com.strgmai.deck.local.exception;

import com.strgmai.types.ModelInstanceId;

/** A model instance's inference server didn't let its memory go: its worker didn't stop it in time. */
public class ModelInstanceStopFailedException extends RuntimeException {
    public ModelInstanceStopFailedException(
            final ModelInstanceId instanceId,
            final String reason
    ) {
        super("Instance %s didn't stop: %s".formatted(instanceId, reason));
    }
}
