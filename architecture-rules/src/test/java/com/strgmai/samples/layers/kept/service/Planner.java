package com.strgmai.samples.layers.kept.service;

/** A service that reaches the boards, and what it stores, through its ports. */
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
