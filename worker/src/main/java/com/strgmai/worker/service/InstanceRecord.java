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
import com.strgmai.worker.process.InferenceServerProcess;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance this worker runs. Its id, request, port and creation never change; its state, failure and process do,
 * and only {@link InstanceService} changes or reads them, under its lock: this class isn't thread-safe on its own.
 * Its process is forgotten once it ends, so the id it had is never mistaken for it later.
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

    /** A starting instance is ready; one stopped, or failed, meanwhile stays so. */
    void markRunning() {
        if (state == STARTING) {
            state = RUNNING;
        }
    }

    /** The inference server couldn't start, or stopped by itself; its process, if it had one, has ended. */
    void markFailed(final String reason) {
        state = FAILED;
        failure = reason;
        process = null;
    }

    void markStopping() {
        state = STOPPING;
    }

    /** The instance as it is now; {@code host} is where it listens, which its address names while it's running. */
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
