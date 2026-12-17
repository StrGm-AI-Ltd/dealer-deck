package com.strgmai.samples.layers.serviceusesadapter.service;

import com.strgmai.samples.layers.serviceusesadapter.client.BoardsClient;

/** Breaks the layers: a service uses an adapter class, not a port. */
public final class Planner {
    public int boardCount() {
        return new BoardsClient().count();
    }
}
