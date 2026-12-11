package com.strgmai.deck.local.client.model;

import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * How a worker is to start an inference server for one part of a model instance: the MAIN part, which answers requests,
 * or a HELPER, which lends its board's GPU to the main part on another board.
 *
 * @param model the name the worker's configuration gives the model
 * @param contextWindow the main part's context window; a helper has none
 * @param share its part of the model's layers: {@link Share#WHOLE} for a model on one worker
 * @param helpers a split model's helpers, for its main part
 */
public record InferenceServerStartRequest(
        InstanceRole role,
        WorkerModelName model,
        @Nullable Integer contextWindow,
        Share share,
        List<HelperServer> helpers
) {
    public InferenceServerStartRequest {
        helpers = List.copyOf(helpers);
    }
}
