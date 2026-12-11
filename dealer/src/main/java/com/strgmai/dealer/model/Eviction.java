package com.strgmai.dealer.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** An eviction the scheduler started: whose lease, on which server and profile, for which client, and why. */
public record Eviction(
        Instant createdAt,
        ClientName victimClient,
        SessionId victimSession,
        ServerName deckServer,
        @Nullable ProfileId profileId,
        ClientName byClient,
        String reason
) {}
