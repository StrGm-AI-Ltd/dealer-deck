package com.strgmai.samples.layers.kept.client;

import com.strgmai.samples.layers.kept.model.Board;
import com.strgmai.samples.layers.kept.service.Boards;
import java.util.List;

/** The adapter implements the core's port. */
public final class BoardsClient implements Boards {
    @Override
    public List<Board> all() {
        return List.of(new Board("board-1", 1));
    }
}
