package com.strgmai.worker.model;

/**
 * An instance that a start request returns. {@code created} is true unless the instance already existed and was started
 * the same way.
 */
public record StartedInstance(InstanceSnapshot instance, boolean created) {}
