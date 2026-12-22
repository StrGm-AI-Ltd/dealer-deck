package com.strgmai.deck.config;

import com.strgmai.types.ServerName;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * What every DECK server is configured with: its name, and the DECK key that DEALER must send (D104). The configuration
 * also sets how many of the most recent leases {@code /metrics/state} reports.
 */
@ConfigurationProperties("deck")
public record DeckProperties(ServerName serverName, String apiKey, int recentLeases) {}
