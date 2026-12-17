package com.strgmai.samples.layers.porttypesinclient.service;

import com.strgmai.samples.layers.porttypesinclient.client.model.BoardReport;

/** Breaks the rule that the core owns its ports' types. */
public final class Planner {
    public String name(final BoardReport report) {
        return report.name();
    }
}
