package com.strgmai.samples.layers.kept.service;

import com.strgmai.samples.layers.kept.model.Board;

/** A port the core owns, for what it stores. */
public interface BoardHistory {
    void record(Board board);
}
