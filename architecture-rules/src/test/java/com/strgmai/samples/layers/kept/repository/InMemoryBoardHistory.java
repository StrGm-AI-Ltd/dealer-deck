package com.strgmai.samples.layers.kept.repository;

import com.strgmai.samples.layers.kept.model.Board;
import com.strgmai.samples.layers.kept.service.BoardHistory;
import java.util.ArrayList;
import java.util.List;

/** The repository implements the core's port. */
public final class InMemoryBoardHistory implements BoardHistory {
    private final List<Board> recordedBoards = new ArrayList<>();

    @Override
    public void record(final Board board) {
        recordedBoards.add(board);
    }
}
