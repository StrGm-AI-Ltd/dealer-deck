package com.strgmai.deck.openai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The timeouts of a chat request to the provider behind this server, whose time limit covers its whole stream. The
 * provider itself, its address and the server's type are in the server's settings ({@code deck_settings}), and its
 * profiles in its database.
 */
@ConfigurationProperties("deck.upstream")
public record UpstreamProperties(
        int connectTimeoutSeconds,
        int requestTimeoutMinutes
) {}
