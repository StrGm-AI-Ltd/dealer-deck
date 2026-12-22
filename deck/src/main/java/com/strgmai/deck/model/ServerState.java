package com.strgmai.deck.model;

import com.strgmai.deck.api.model.Implementation;
import com.strgmai.deck.api.model.WorkerState;
import com.strgmai.types.ServerName;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A DECK server's state at one moment: its profiles, its most recent leases and what its leases have cost. For a
 * simulated server, the state also has its workers. {@code provider}: the provider behind it, for a provider-backed
 * server.
 */
// TODO(#104): spendUsd becomes a money amount with its currency, not a bare double whose name alone gives its currency
public record ServerState(
        ServerName serverName,
        Implementation implementation,
        @Nullable String provider,
        List<OfferedProfile> profiles,
        List<LeaseSnapshot> leases,
        List<Worker> workers,
        double spendUsd
) {

    /** A simulated worker: the profile loaded on it, or {@code loading <profile id>}, and whether it's leased. */
    public record Worker(String id, String loadedProfile, WorkerState state) {}
}
