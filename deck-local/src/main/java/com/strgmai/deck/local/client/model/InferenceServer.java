package com.strgmai.deck.local.client.model;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An inference server a worker runs for one part of a model instance, as the worker reports it: llama.cpp's
 * {@code llama-server} for the MAIN part, which answers requests, or its {@code rpc-server} for a HELPER.
 *
 * @param instanceId the model instance it's a part of, whose id every part shares
 * @param share its part of the model's layers, as DECK sent it: a plan, since llama.cpp's own memory fit places them
 * @param address where it answers, once it's running
 * @param failure why it failed, if it did
 */
public record InferenceServer(
        ModelInstanceId instanceId,
        InstanceRole role,
        WorkerModelName model,
        Share share,
        InstanceState state,
        @Nullable InferenceServerAddress address,
        @Nullable String failure,
        Instant createdAt
) {}
