package com.strgmai.deck.local.client.model;

import com.strgmai.types.InstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An inference server a worker runs, as it reports it.
 *
 * @param share its part of a split model's layers, as DECK sent it: a plan, since llama.cpp's own memory fit places them
 * @param address where it answers, once it's running
 * @param failure why it failed, if it did
 */
public record WorkerInstance(
        InstanceId id,
        InstanceRole role,
        WorkerModelName model,
        Share share,
        InstanceState state,
        @Nullable String address,
        @Nullable String failure,
        Instant createdAt
) {}
