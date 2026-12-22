package com.strgmai.dealer.ui.model;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.dealer.api.model.SessionLeaseState;
import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A session: its client and model, and the DECK server and profile of its lease, if it holds one. It also has the
 * lease's state and age, how long the session has been idle, and its requests, tokens and cost.
 */
// TODO(#104): money amounts with their currency, instead of a bare double in an implied currency
public record SessionSnapshot(
        ClientName client,
        SessionId sessionId,
        @Nullable ModelName model,
        @Nullable ServerName deckServer,
        @Nullable ServerType serverType,
        @Nullable ModelProfileId profileId,
        SessionLeaseState leaseState,
        @Nullable Duration leaseAge,
        Duration idle,
        int requests,
        long promptTokens,
        long cachedTokens,
        long completionTokens,
        double costUsd
) {}
