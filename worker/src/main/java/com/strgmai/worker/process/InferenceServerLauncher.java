package com.strgmai.worker.process;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.model.InstanceRequest;
import java.io.IOException;
import java.util.Optional;

/** Starts inference servers, and finds them again after the worker restarts. */
public interface InferenceServerLauncher {
    /** Starts {@code request}'s inference server on {@code port}; throws if its process can't be started. */
    InferenceServerProcess start(ModelInstanceId instanceId, InstanceRequest request, int port) throws IOException;

    /**
     * The process {@code pid}, if it still runs and is the role's server on {@code port}: never another process that
     * took the id after the server ended.
     */
    Optional<InferenceServerProcess> find(long pid, InstanceRole role, int port);
}
