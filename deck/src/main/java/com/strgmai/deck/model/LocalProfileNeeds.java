package com.strgmai.deck.model;

import com.strgmai.types.MemoryBytes;

/**
 * What a profile on the LOCAL server needs to run: the engine its workers must run, and the memory it needs in total.
 * Never which workers: DECK chooses them.
 */
public record LocalProfileNeeds(Engine engine, MemoryBytes memoryBytes) {}
