package com.strgmai.deck.local.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the LOCAL server works with its workers' programs.
 *
 * @param workerConnectTimeout how long to wait for a worker's program to accept a connection
 * @param workerReadTimeout how long to wait for its answer; none of its calls waits for a model to load
 * @param readinessInterval how often a starting instance, or a stopping one, is asked about
 * @param loadTimeout how long an instance may take to load before its start fails
 * @param stopTimeout how long a stopping instance may take to free its memory
 * @param chatIdleTimeout how long a chat's answer from a board's inference server may send nothing, once it has started,
 *        before it's cut off (#426)
 * @param chatMaxDuration the most a chat with a board's inference server may take, from its request to its answer's end;
 *        it also bounds the wait for the answer to start
 * @param reconcileInterval how long after one reconciliation with the boards the next one starts; scheduling reads it
 *        from its key, {@code deck.local.reconcile-interval}, so it's bound here to be checked when the server starts
 */
@ConfigurationProperties("deck.local")
public record LocalProperties(
        Duration workerConnectTimeout,
        Duration workerReadTimeout,
        Duration readinessInterval,
        Duration loadTimeout,
        Duration stopTimeout,
        Duration chatIdleTimeout,
        Duration chatMaxDuration,
        Duration reconcileInterval
) {}
