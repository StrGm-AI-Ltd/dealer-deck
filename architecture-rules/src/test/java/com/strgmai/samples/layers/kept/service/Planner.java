package com.strgmai.samples.layers.kept.service;

/** A service that reaches the boards through its port. */
public final class Planner {
    private final Boards boards;

    public Planner(final Boards boards) {
        this.boards = boards;
    }

    public int boardCount() {
        return boards.all().size();
    }
}
