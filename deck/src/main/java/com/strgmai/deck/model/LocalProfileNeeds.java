package com.strgmai.deck.model;

import com.strgmai.types.MemoryBytes;

/**
 * What a profile on the LOCAL server needs to run: the engine that its workers must run, and the memory that it needs
 * in total. It doesn't name the workers: DECK chooses them.
 */
public record LocalProfileNeeds(Engine engine, MemoryBytes memoryBytes) {}
