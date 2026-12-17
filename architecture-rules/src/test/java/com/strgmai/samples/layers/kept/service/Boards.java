package com.strgmai.samples.layers.kept.service;

import com.strgmai.samples.layers.kept.model.Board;
import java.util.List;

/** A port the core owns. */
public interface Boards {
    List<Board> all();
}
