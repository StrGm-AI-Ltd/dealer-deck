package com.strgmai.deck.local.client.config;

import java.time.Duration;

/** How long to wait for a worker's program: to connect, and for its answer. None of its calls waits for a model to load. */
public record WorkerTimeouts(Duration connect, Duration read) {}
