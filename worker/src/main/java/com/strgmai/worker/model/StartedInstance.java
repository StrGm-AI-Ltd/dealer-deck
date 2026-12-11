package com.strgmai.worker.model;

/** An instance a start request returns: {@code created} unless it already existed, started the same way. */
public record StartedInstance(InstanceSnapshot instance, boolean created) {}
