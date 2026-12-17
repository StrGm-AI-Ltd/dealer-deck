package com.strgmai.deck.local.service.capacity;

import com.strgmai.deck.model.Worker;
import java.util.List;

/** Where a new instance goes: a worker with room for it, once its idle {@code victims} are stopped, if it has any. */
public record ModelInstancePlacement(Worker worker, List<LiveModelInstance> victims) {
    public ModelInstancePlacement {
        victims = List.copyOf(victims);
    }
}
