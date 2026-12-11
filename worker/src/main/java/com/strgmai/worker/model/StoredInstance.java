package com.strgmai.worker.model;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance as the worker keeps it between runs, with its process, so it finds the process again after it restarts.
 *
 * @param pid its inference server's process id, once it has one
 * @param processStartedAt when that process started, which tells it from a later process with the same id
 */
public record StoredInstance(
        InstanceId id,
        InstanceRequest request,
        int port,
        @Nullable Long pid,
        @Nullable Instant processStartedAt,
        InstanceState state,
        @Nullable String failure,
        Instant createdAt
) {}
