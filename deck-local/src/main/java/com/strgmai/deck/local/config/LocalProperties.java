package com.strgmai.deck.local.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the LOCAL server works with its workers' programs. Its reconciliation with the boards runs every
 * {@code deck.local.reconcile-interval-millis}, which scheduling reads directly.
 *
 * @param workerConnectTimeout how long to wait for a worker's program to accept a connection
 * @param workerReadTimeout how long to wait for its answer; none of its calls waits for a model to load
 * @param readinessInterval how often a starting instance, or a stopping one, is asked about
 * @param loadTimeout how long an instance may take to load before its start fails
 * @param stopTimeout how long a stopping instance may take to free its memory
 */
@ConfigurationProperties("deck.local")
public record LocalProperties(
        Duration workerConnectTimeout,
        Duration workerReadTimeout,
        Duration readinessInterval,
        Duration loadTimeout,
        Duration stopTimeout
) {}
