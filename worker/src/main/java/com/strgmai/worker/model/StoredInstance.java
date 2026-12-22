package com.strgmai.worker.model;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.InstanceState;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance as the worker keeps it between runs. While its process runs, the stored instance includes the process. So
 * the worker finds the process again after the worker itself restarts.
 *
 * @param pid its inference server's process id, while the server runs
 */
public record StoredInstance(
        ModelInstanceId id,
        InstanceRequest request,
        int port,
        @Nullable Long pid,
        InstanceState state,
        @Nullable String failure,
        Instant createdAt
) {}
