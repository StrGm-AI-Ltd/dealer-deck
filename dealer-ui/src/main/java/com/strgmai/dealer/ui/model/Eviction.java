package com.strgmai.dealer.ui.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** An eviction: when, whose session lost its lease on which DECK server and profile, for which client, and why. */
public record Eviction(
        Instant createdAt,
        ClientName victimClient,
        SessionId victimSession,
        ServerName deckServer,
        @Nullable ModelProfileId profileId,
        ClientName byClient,
        String reason
) {}
