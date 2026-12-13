package com.strgmai.deck.local.service;

import com.strgmai.deck.model.Worker;
import java.util.List;

/** Where a new instance goes: a worker with room for it, once its idle {@code victims} are stopped, if it has any. */
record Placement(Worker worker, List<LiveModelInstance> victims) {
    Placement {
        victims = List.copyOf(victims);
    }
}
