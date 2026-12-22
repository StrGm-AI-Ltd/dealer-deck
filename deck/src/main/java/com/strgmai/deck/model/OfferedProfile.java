package com.strgmai.deck.model;

import com.strgmai.deck.api.model.Readiness;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A model profile that a DECK server offers: its model and context window, how its weights are stored, and whether it's
 * loaded. It also has its prices and its lease capacity.
 * <ul>
 * <li>{@code provider}: the provider behind it, for a provider-backed server.</li>
 * <li>{@code leaseReductions}: what a lease on it takes from the server's other profiles.</li>
 * <li>{@code maxLeases}: its lease budget (null = unbounded).</li>
 * <li>{@code speeds}: its prefill and decode speeds by context size, for a simulated server.</li>
 * </ul>
 */
public record OfferedProfile(
        ModelProfileId id,
        ModelName modelName,
        @Nullable String provider,
        int contextWindow,
        @Nullable Quantization quantization,
        Readiness readiness,
        @Nullable Integer loadingTimeMs,
        List<LeaseReduction> leaseReductions,
        Prices prices,
        @Nullable Integer maxLeases,
        int activeLeases,
        List<SpeedPoint> speeds
) {

    /** How the weights are stored, such as {@code q4_k_m}, and their bits per weight, if known. */
    public record Quantization(String format, @Nullable Double bitsPerWeight) {}

    /** A lease on the profile takes {@code leases} leases from profile {@code profileId}. */
    public record LeaseReduction(ModelProfileId profileId, int leases) {}

    /** Prices per million tokens. */
    // TODO(#104): money amounts with their currency, instead of bare doubles in an implied currency
    public record Prices(double inputPerMTok, double cachedInputPerMTok, double outputPerMTok) {

        /** A profile's prices in force, as the API reports them. */
        public static Prices of(final TokenPrices tokenPrices) {
            return new Prices(
                    tokenPrices.inputPerMTok(),
                    tokenPrices.cachedInputPerMTok(),
                    tokenPrices.outputPerMTok()
            );
        }
    }

    /** The prefill and decode speeds at a context size. */
    public record SpeedPoint(
            int contextTokens,
            double prefillTokensPerSecond,
            double decodeTokensPerSecond
    ) {}
}
