package com.strgmai.worker.model;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance as the worker keeps it between runs, with its process while it runs, so the worker finds the process
 * again after it restarts.
 *
 * @param pid its inference server's process id, while the server runs
 */
public record StoredInstance(
        InstanceId id,
        InstanceRequest request,
        int port,
        @Nullable Long pid,
        InstanceState state,
        @Nullable String failure,
        Instant createdAt
) {}
