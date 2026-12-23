package com.strgmai.deck.local.service.capacity;

import com.strgmai.types.ModelProfileId;
import com.strgmai.worker.api.model.InstanceRole;

/**
 * A worker's refusal to start an instance's part of profile {@code profileId} in {@code role}, for a reason that the
 * same start would meet again. It keeps the worker out of that profile's parts in that role until the worker reports a
 * changed configuration, or DECK restarts (D423, D424, D426). A refused MAIN start covers one-worker instances too,
 * whose one part is their MAIN part.
 */
record Refusal(ModelProfileId profileId, InstanceRole role) {}
