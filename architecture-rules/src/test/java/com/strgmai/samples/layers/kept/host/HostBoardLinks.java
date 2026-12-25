package com.strgmai.samples.layers.kept.host;

import com.strgmai.samples.layers.kept.service.BoardLinks;

/** A host adapter implements the core's port. */
public final class HostBoardLinks implements BoardLinks {
    @Override
    public boolean linkIsUp() {
        return true;
    }
}
