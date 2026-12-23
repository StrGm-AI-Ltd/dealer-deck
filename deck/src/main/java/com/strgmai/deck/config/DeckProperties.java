package com.strgmai.deck.config;

import com.strgmai.types.ServerName;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * What every DECK server is configured with: its name, and the DECK key that DEALER must send (D104). The configuration
 * also sets how many of the most recent leases {@code /metrics/state} reports. The key has no default, and a blank one
 * stops the server at startup (#413): a request with an empty bearer key would match it.
 */
@ConfigurationProperties("deck")
public record DeckProperties(ServerName serverName, String apiKey, int recentLeases) {
    public DeckProperties {
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("deck.api-key must not be blank");
        }
    }
}
