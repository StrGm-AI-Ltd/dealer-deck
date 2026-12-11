package com.strgmai.deck.client.model;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.types.LeaseId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A lease a DECK server granted: its state, and when it became ready, once it has. */
public record DeckLease(LeaseId id, LeaseState state, @Nullable Instant readyAt) {}
