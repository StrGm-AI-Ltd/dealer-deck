package com.strgmai.dealer.model;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.dealer.api.model.SessionLeaseState;
import com.strgmai.types.ClientName;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A session's state at one moment, as the scheduler reports it: its requests in flight, its usage, and its lease, if
 * the session holds one. {@code modelName} is the model of the session's lease, or of its last one. {@code leaseAge} is
 * how long the lease has been ready, and {@code idle} is how long the session has had no request in flight.
 */
// TODO(#104): costUsd becomes a money amount with its currency, instead of a bare double. Only the name costUsd gives
// the currency
public record SessionSnapshot(
        ClientName clientName,
        SessionId sessionId,
        @Nullable ModelName modelName,
        @Nullable ServerName deckServer,
        @Nullable ServerType serverType,
        @Nullable ModelProfileId profileId,
        @Nullable LeaseId leaseId,
        SessionLeaseState leaseState,
        @Nullable Duration leaseAge,
        Duration idle,
        int inFlight,
        boolean evictPending,
        int requests,
        long promptTokens,
        long cachedTokens,
        long completionTokens,
        double costUsd
) {}
