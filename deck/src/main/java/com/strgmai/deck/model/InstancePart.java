package com.strgmai.deck.model;

/**
 * A model instance's part on one worker: the memory DECK sets aside there, and its share of the model's layers, which
 * DECK plans and the engine's own memory fit places (D398). An instance on one worker has one part, with a share of 1.
 */
public record InstancePart(WorkerId workerId, long memoryBytes, double share) {
    public InstancePart {
        if (memoryBytes <= 0) {
            throw new IllegalArgumentException("An instance part's memory must be positive, not " + memoryBytes);
        }
        if (share <= 0 || share > 1) {
            throw new IllegalArgumentException("An instance part's share must be above 0 and at most 1, not " + share);
        }
    }
}
