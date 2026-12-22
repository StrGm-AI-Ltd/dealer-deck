package com.strgmai.deck.client.model;

import com.strgmai.deck.api.model.Implementation;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A DECK server's state: what the server is, its provider and what it has spent. It also holds the server's profiles
 * and workers. A server may have no provider, and a server without workers has none.
 */
// TODO(#104): money amounts with their currency, instead of a bare double in an implied currency
public record DeckServerState(
        Implementation implementation,
        @Nullable String provider,
        double spendUsd,
        List<DeckProfileState> profiles,
        List<DeckWorker> workers
) {}
