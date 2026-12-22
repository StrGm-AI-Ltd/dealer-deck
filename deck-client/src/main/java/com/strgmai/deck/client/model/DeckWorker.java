package com.strgmai.deck.client.model;

import com.strgmai.deck.api.model.WorkerState;

/**
 * A worker on a DECK server, as the server reports it: the profile that it has loaded (or is loading), and its state.
 */
public record DeckWorker(String id, String loadedProfile, WorkerState state) {}
