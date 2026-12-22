package com.strgmai.dealer.model;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.types.ModelName;
import com.strgmai.types.ServerName;
import org.jspecify.annotations.Nullable;

/**
 * A model that DEALER offers: a virtual {@code auto-*} tier or a DECK profile. DEALER owns the tiers. DEALER lists a
 * DECK profile by its id, and the profile's DECK server owns it.
 */
public record ListedModel(
        ModelName modelName,
        String ownedBy,
        @Nullable ServerName deckServer,
        @Nullable ServerType serverType,
        int contextWindow,
        boolean virtual
) {}
