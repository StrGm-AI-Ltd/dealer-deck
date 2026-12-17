package com.strgmai.samples.domain.broken.model;

import com.strgmai.samples.domain.broken.config.LeaseSettings;

/** Breaks the plain domain model: it holds a configuration record. */
public record Lease(String id, LeaseSettings settings) {}
