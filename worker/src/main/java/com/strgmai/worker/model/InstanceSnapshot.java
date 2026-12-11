package com.strgmai.worker.model;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance as it is at one moment.
 *
 * @param address its host and port, while it's running
 * @param failure why it failed, once it has
 */
public record InstanceSnapshot(
        InstanceId id,
        InstanceRequest request,
        InstanceState state,
        @Nullable String address,
        @Nullable String failure,
        Instant createdAt
) {}
