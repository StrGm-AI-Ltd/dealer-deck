package com.strgmai.samples.layers.kept.service;

import com.strgmai.samples.layers.kept.model.Board;

/** A port that the core owns, for what the core stores. */
public interface BoardHistory {
    void record(Board board);
}
