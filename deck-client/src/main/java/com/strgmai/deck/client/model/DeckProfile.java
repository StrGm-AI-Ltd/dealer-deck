package com.strgmai.deck.client.model;

import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.util.List;

/**
 * A model profile a DECK server offers, as a client routes and prices by it. {@code reducedProfileIds}: the profiles
 * on the same server whose leases a lease on this one reduces.
 */
public record DeckProfile(
        ModelProfileId id,
        ModelName modelName,
        int contextWindow,
        TokenPrices prices,
        List<ModelProfileId> reducedProfileIds
) {

    /** Whether the profile's context window holds at least {@code minContextWindow} tokens. */
    public boolean fitsContext(final int minContextWindow) {
        return contextWindow >= minContextWindow;
    }

    /** Whether a lease on this profile reduces the leases {@code otherId} can grant. Any reduction counts. */
    public boolean reduces(final ModelProfileId otherId) {
        return reducedProfileIds.contains(otherId);
    }
}
