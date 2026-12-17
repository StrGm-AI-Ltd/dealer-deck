package com.strgmai.samples.layers.kept.controller;

import com.strgmai.samples.layers.kept.service.Planner;

/** A driving adapter calls the core. */
public final class PlannerController {
    private final Planner planner;

    public PlannerController(final Planner planner) {
        this.planner = planner;
    }

    public int boards() {
        return planner.boardCount();
    }
}
