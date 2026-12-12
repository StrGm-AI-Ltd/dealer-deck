package com.strgmai.deck.model;

import com.strgmai.types.Share;
import com.strgmai.worker.api.model.InstanceRole;

/**
 * A model instance's part on one worker: its role, the memory DECK sets aside there, and its share of the model's
 * layers, which DECK plans and the engine's own memory fit places (D398). The MAIN part answers at the instance's
 * address; each HELPER lends its worker's memory to it (D402). An instance on one worker has one MAIN part, with all of
 * the model.
 */
public record ModelInstancePart(
        WorkerId workerId,
        InstanceRole role,
        long memoryBytes,
        Share share
) {
    public ModelInstancePart {
        if (memoryBytes <= 0) {
            throw new IllegalArgumentException("A model instance part's memory must be positive, not " + memoryBytes);
        }
    }
}
