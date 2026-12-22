package com.strgmai.deck.model;

import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import com.strgmai.types.WorkerModelName;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A model profile on offer: one model definition served one way on this server, with the prices in force (the domain
 * model's {@code model_profile} and {@code profile_price}).
 *
 * @param id the profile's name, which DECK's v0.5 API calls its id (until #175)
 * @param modelName the name of the model definition that it serves, which DEALER's clients may ask for
 * @param loadingTime how long it takes to load; null without a load step
 * @param maxConcurrency the most leases that it allows at once; null for no limit
 * @param upstreamModelName the provider's own name for the model, which never leaves DECK
 * @param prices the prices in force, per million tokens, in the server's currency
 * @param localNeeds the engine and memory that it needs on the LOCAL server; null on the EXTERNAL one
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
) {
    /**
     * The name that a LOCAL profile's workers give its model. The profile keeps that name as its upstream model name
     * (D403). None if that name couldn't be a worker's model name.
     */
    public Optional<WorkerModelName> workerModelName() {
        return WorkerModelName.isWorkerModelName(upstreamModelName.value())
                ? Optional.of(new WorkerModelName(upstreamModelName.value()))
                : Optional.empty();
    }
}
