package com.strgmai.deck.config;

import com.strgmai.types.ApiKey;
import com.strgmai.types.ServerName;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * What every DECK server is configured with: its name, and the DECK key that DEALER must send (D104). The configuration
 * also sets how many of the most recent leases {@code /metrics/state} reports. The key has no default (#413): a missing
 * or short key stops the server at startup.
 */
@ConfigurationProperties("deck")
public record DeckProperties(ServerName serverName, ApiKey apiKey, int recentLeases) {
    /** The configuration's form: the key bound as text, so that a refused key is never printed (#534). */
    @ConstructorBinding
    public DeckProperties(
            final ServerName serverName,
            final @Nullable String apiKey,
            final int recentLeases
    ) {
        this(serverName, ApiKey.fromConfiguration(apiKey, "deck.api-key is missing"), recentLeases);
    }
}
