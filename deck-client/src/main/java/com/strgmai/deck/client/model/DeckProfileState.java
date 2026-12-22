package com.strgmai.deck.client.model;

import com.strgmai.deck.api.model.Readiness;
import com.strgmai.types.ModelProfileId;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A model profile's state on its DECK server.
 * <ul>
 * <li>{@code loadingTime}: how long it takes to load the profile, if DECK says.</li>
 * <li>{@code activeLeases}, and {@code maxLeases}: its budget of leases, or null when it has none.</li>
 * <li>{@code reductions}: what a lease on it takes from the other profiles' budgets.</li>
 * </ul>
 */
public record DeckProfileState(
        ModelProfileId id,
        int contextWindow,
        Readiness readiness,
        @Nullable Duration loadingTime,
        int activeLeases,
        @Nullable Integer maxLeases,
        List<Reduction> reductions
) {

    /** A lease on the profile reduces {@code profileId}'s budget by {@code leases}. */
    public record Reduction(ModelProfileId profileId, int leases) {}
}
