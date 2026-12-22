package com.strgmai.worker.model;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance as it is at one moment.
 *
 * @param address where it listens, while it's running
 * @param failure why it failed, once it has failed
 */
public record InstanceSnapshot(
        ModelInstanceId id,
        InstanceRequest request,
        InstanceState state,
        @Nullable InferenceServerAddress address,
        @Nullable String failure,
        Instant createdAt
) {}
