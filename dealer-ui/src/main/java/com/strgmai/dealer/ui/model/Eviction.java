package com.strgmai.dealer.ui.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An eviction: when it happened, whose session lost its lease, and on which DECK server and profile. It also says which
 * client's request evicted the lease, and why.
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
