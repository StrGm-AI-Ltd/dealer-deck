package com.strgmai.dealer.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An eviction that the scheduler started: whose lease, on which server and profile, which client's request evicted it,
 * and why.
 */
public record Eviction(
        Instant createdAt,
        ClientName victimClient,
        SessionId victimSession,
        ServerName deckServer,
        @Nullable ModelProfileId profileId,
        ClientName byClient,
        String reason
) {}
