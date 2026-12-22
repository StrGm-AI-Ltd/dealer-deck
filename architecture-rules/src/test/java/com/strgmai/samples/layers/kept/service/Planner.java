package com.strgmai.samples.layers.kept.service;

/** A service that uses its ports to reach the boards and what it stores. */
public final class Planner {
    private final Boards boards;
    private final BoardHistory boardHistory;

    public Planner(final Boards boards, final BoardHistory boardHistory) {
        this.boards = boards;
        this.boardHistory = boardHistory;
    }

    public int boardCount() {
        boards.all().forEach(boardHistory::record);
        return boards.all().size();
    }
}
