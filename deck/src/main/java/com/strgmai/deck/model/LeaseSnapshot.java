package com.strgmai.deck.model;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A lease at one moment: its state, and when it was created and became ready. It also holds its session's usage on it
 * so far, and its profile's prices when the lease was granted.
 */
public record LeaseSnapshot(
        LeaseId id,
        ModelProfileId profileId,
        LeaseState state,
        SessionRef sessionRef,
        Instant createdAt,
        @Nullable Instant readyAt,
        TokenUsage usage,
        TokenPrices prices
) {

    /** What its usage has cost so far. */
    // TODO(#104): a money amount with its currency, instead of a bare double
    public double costUsd() {
        return prices.costUsd(usage.promptTokens(), usage.cachedTokens(), usage.completionTokens());
    }

    /** Tokens used on a lease; {@code estimated} when the provider sent no usage for some completion. */
    public record TokenUsage(
            long promptTokens,
            long cachedTokens,
            long completionTokens,
            boolean estimated
    ) {}
}
