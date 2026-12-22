package com.strgmai.deck.openai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The timeouts of a chat request to the provider behind this server (#426):
 * <ul>
 * <li>{@code connectTimeoutSeconds}: the timeout to connect;</li>
 * <li>{@code chatIdleSeconds}: once the answer has started, how long it may send nothing before it's cut off;</li>
 * <li>{@code chatMaxMinutes}: the longest time that the whole chat may take. It also bounds the wait for the answer to
 * start.</li>
 * </ul>
 * The provider itself, its address and the server's type are in the server's settings ({@code deck_settings}). The
 * server's profiles are in its database.
 */
@ConfigurationProperties("deck.upstream")
public record UpstreamProperties(
        int connectTimeoutSeconds,
        int chatIdleSeconds,
        int chatMaxMinutes
) {}
