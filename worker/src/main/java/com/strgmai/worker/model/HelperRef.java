package com.strgmai.worker.model;

import com.strgmai.types.InferenceServerAddress;

/** A helper that a split model's main instance uses: its host and port, and its planned share of the model. */
public record HelperRef(InferenceServerAddress address, double share) {}
