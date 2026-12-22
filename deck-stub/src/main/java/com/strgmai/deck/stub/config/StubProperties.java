package com.strgmai.deck.stub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code timeFactor} scales every simulated duration: for example, 0.5 runs the stub twice as fast. If a chat request's
 * lease is still loading, the request waits up to {@code loadingWaitSeconds} for it. It checks the lease every
 * {@code loadingPollMillis}.
 */
@ConfigurationProperties("deck")
public record StubProperties(double timeFactor, int loadingWaitSeconds, int loadingPollMillis) {}
