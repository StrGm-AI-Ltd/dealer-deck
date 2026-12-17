package com.strgmai.samples.domain.kept.model;

import java.time.Instant;

/** Plain Java: the JDK, primitives and arrays of them. */
public record Lease(String id, Instant createdAt, int priority, byte[] digest) {}
