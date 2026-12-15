package com.strgmai.deck.model;

import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A model profile on offer: one model definition served one way on this server, with the prices in force (the domain
 * model's {@code model_profile} and {@code profile_price}).
 *
 * @param id the profile's name, which DECK's v0.5 API calls its id (until #175)
 * @param modelName the name of the model definition it serves, which DEALER's clients may ask for
 * @param loadingTime how long it takes to load; null without a load step
 * @param maxConcurrency the most leases it allows at once; null for no limit
 * @param upstreamModelName the provider's own name for the model, which never leaves DECK
 * @param prices the prices in force, per million tokens, in the server's currency
 * @param localNeeds the engine and memory it needs on the LOCAL server; null on the EXTERNAL one
 */
public record ModelProfile(
        ModelProfileId id,
        ModelName modelName,
        int contextWindow,
        @Nullable Duration loadingTime,
        @Nullable Integer maxConcurrency,
        ModelName upstreamModelName,
        TokenPrices prices,
        @Nullable LocalProfileNeeds localNeeds
) {}
