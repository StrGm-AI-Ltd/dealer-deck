package com.strgmai.deck.client.model;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.types.LeaseId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A lease that a DECK server granted, with its state. Once the lease is ready, it also holds the time when the lease
 * became ready.
 */
public record DeckLease(LeaseId id, LeaseState state, @Nullable Instant readyAt) {}
