package com.strgmai.deck.model;

/**
 * What a profile on the LOCAL server needs to run: the engine its workers must run, and the memory it needs in total.
 * Never which workers: DECK chooses them.
 */
public record LocalProfileNeeds(Engine engine, long memoryBytes) {
    public LocalProfileNeeds {
        if (memoryBytes <= 0) {
            throw new IllegalArgumentException("A profile's memory must be positive, not " + memoryBytes);
        }
    }
}
