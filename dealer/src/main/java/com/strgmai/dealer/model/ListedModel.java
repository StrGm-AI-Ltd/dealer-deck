package com.strgmai.dealer.model;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.types.ModelName;
import com.strgmai.types.ServerName;
import org.jspecify.annotations.Nullable;

/**
 * A model DEALER offers: a virtual {@code auto-*} tier, owned by DEALER, or a DECK profile, listed by its id and owned
 * by its DECK server.
 */
public record ListedModel(
        ModelName modelName,
        String ownedBy,
        @Nullable ServerName deckServer,
        @Nullable ServerType serverType,
        int contextWindow,
        boolean virtual
) {}
