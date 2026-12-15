package com.strgmai.deck.openai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The timeouts of a chat request to the provider behind this server (#426): to connect; how long its answer may send
 * nothing, once it has started, before it's cut off ({@code chatIdleSeconds}); and the most the whole chat may take,
 * which also bounds the wait for the answer to start ({@code chatMaxMinutes}). The provider itself, its address and the
 * server's type are in the server's settings ({@code deck_settings}), and its profiles in its database.
 */
@ConfigurationProperties("deck.upstream")
public record UpstreamProperties(
        int connectTimeoutSeconds,
        int chatIdleSeconds,
        int chatMaxMinutes
) {}
