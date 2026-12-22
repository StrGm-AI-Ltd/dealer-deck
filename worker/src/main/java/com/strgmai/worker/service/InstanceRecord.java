package com.strgmai.worker.service;

import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceState.STARTING;
import static com.strgmai.worker.api.model.InstanceState.STOPPING;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.InstanceSnapshot;
import com.strgmai.worker.model.StoredInstance;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance that this worker runs. Its id, request, port and creation never change. Its state, failure and process do
 * change. Only {@link InstanceService} changes or reads them, under the service's lock. This class isn't thread-safe on
 * its own.
 *
 * <p>Once the process ends, the instance forgets it, so the id that the process had is never mistaken for that process
 * later.
 */
final class InstanceRecord {
    private final ModelInstanceId id;
    private final InstanceRequest request;
    private final int port;
    private final Instant createdAt;
    private InstanceState state;
    private @Nullable String failure;
    private @Nullable InferenceServerProcess process;

    InstanceRecord(
            final ModelInstanceId id,
            final InstanceRequest request,
            final int port,
            final Instant createdAt,
            final InstanceState state,
            final @Nullable String failure,
            final @Nullable InferenceServerProcess process
    ) {
        this.id = id;
        this.request = request;
        this.port = port;
        this.createdAt = createdAt;
        this.state = state;
        this.failure = failure;
        this.process = process;
    }

    ModelInstanceId id() {
        return id;
    }

    InstanceRequest request() {
        return request;
    }

    int port() {
        return port;
    }

    Instant createdAt() {
        return createdAt;
    }

    InstanceState state() {
        return state;
    }

    @Nullable InferenceServerProcess process() {
        return process;
    }

    /** A starting instance is ready. An instance that stopped or failed meanwhile keeps its state. */
    void markRunning() {
        if (state == STARTING) {
            state = RUNNING;
        }
    }

    /**
     * The inference server couldn't start, or stopped by itself. If the server had a process, that process has ended.
     */
    void markFailed(final String reason) {
        state = FAILED;
        failure = reason;
        process = null;
    }

    void markStopping() {
        state = STOPPING;
    }

    /**
     * The instance as it is now. {@code host} is where the instance listens. The instance's address names the host
     * while the instance is running.
     */
    InstanceSnapshot snapshot(final IpAddress host) {
        return new InstanceSnapshot(
                id,
                request,
                state,
                state == RUNNING ? InferenceServerAddress.of(host, port) : null,
                failure,
                createdAt
        );
    }

    /** The instance as the worker keeps it between runs. */
    StoredInstance stored() {
        return new StoredInstance(
                id,
                request,
                port,
                mapNullable(process, InferenceServerProcess::pid),
                state,
                failure,
                createdAt
        );
    }
}
