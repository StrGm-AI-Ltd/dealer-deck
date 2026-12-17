package com.strgmai.samples.layers.serviceusesrepository.service;

import com.strgmai.samples.layers.serviceusesrepository.repository.BoardTable;

/** Breaks the layers: a service uses a repository class, not a port. */
public final class Planner {
    public int boardCount() {
        return new BoardTable().count();
    }
}
