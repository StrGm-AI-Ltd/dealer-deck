package com.strgmai.worker.model;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.process.InferenceServerProcess;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An instance this worker runs. Its id, request, port and creation never change; its state, failure and process do,
 * and only {@code InstanceService} changes or reads them, under its lock: this class isn't thread-safe on its own.
 */
public final class InstanceRecord {
    private final InstanceId id;
    private final InstanceRequest request;
    private final int port;
    private final Instant createdAt;
    private InstanceState state;
    private @Nullable String failure;
    private @Nullable InferenceServerProcess process;

    public InstanceRecord(
            final InstanceId id,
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

    public InstanceId id() {
        return id;
    }

    public InstanceRequest request() {
        return request;
    }

    public int port() {
        return port;
    }

    public InstanceState state() {
        return state;
    }

    public @Nullable InferenceServerProcess process() {
        return process;
    }

    /** A starting instance is ready; one stopped, or failed, meanwhile stays so. */
    public void markRunning() {
        if (state == InstanceState.STARTING) {
            state = InstanceState.RUNNING;
        }
    }

    /** The inference server couldn't start, or stopped by itself. */
    public void markFailed(final String reason) {
        state = InstanceState.FAILED;
        failure = reason;
    }

    public void markStopping() {
        state = InstanceState.STOPPING;
    }

    /** The instance as it is now; {@code host} is where it listens, which its address names while it's running. */
    public InstanceSnapshot snapshot(final String host) {
        return new InstanceSnapshot(id, request, state, state == InstanceState.RUNNING ? host + ":" + port : null, failure, createdAt);
    }

    /** The instance as the worker keeps it between runs. */
    public StoredInstance stored() {
        return new StoredInstance(id, request, port, process == null ? null : process.pid(), process == null ? null : process.startedAt(),
                state, failure, createdAt);
    }
}
