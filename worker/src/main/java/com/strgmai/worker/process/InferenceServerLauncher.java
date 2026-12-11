package com.strgmai.worker.process;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.model.InstanceRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Starts inference servers, and finds them again after the worker restarts. */
public interface InferenceServerLauncher {
    /** Starts {@code request}'s inference server on {@code port}; throws if its process can't be started. */
    InferenceServerProcess start(InstanceId instanceId, InstanceRequest request, int port) throws IOException;

    /** The process {@code pid}, if it still runs and is the one that started at {@code startedAt}. */
    Optional<InferenceServerProcess> find(long pid, @Nullable Instant startedAt);
}
