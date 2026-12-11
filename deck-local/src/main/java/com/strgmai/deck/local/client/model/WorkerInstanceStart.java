package com.strgmai.deck.local.client.model;

import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * How a worker is to start an instance: a main instance, which answers requests, or a helper, which lends its board's
 * GPU to a split model's main instance on another board.
 *
 * @param model the name the worker's configuration gives the model
 * @param contextWindow a main instance's context window; a helper has none
 * @param share its part of the model's layers: {@link Share#WHOLE} for a model on one worker
 * @param helpers a split model's helpers, for its main instance
 */
public record WorkerInstanceStart(
        InstanceRole role,
        WorkerModelName model,
        @Nullable Integer contextWindow,
        Share share,
        List<WorkerInstanceHelper> helpers
) {
    public WorkerInstanceStart {
        helpers = List.copyOf(helpers);
    }
}
