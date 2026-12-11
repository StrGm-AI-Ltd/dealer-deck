package com.strgmai.worker.model;

/** A helper a split model's main instance uses: its host and port, and its planned share of the model. */
public record HelperRef(String address, double share) {}
