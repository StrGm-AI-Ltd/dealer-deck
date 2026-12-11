package com.strgmai.worker.client;

import com.strgmai.worker.api.model.InstanceRole;

/** Whether a starting inference server is ready. */
public interface ReadinessProbe {
    boolean isReady(InstanceRole role, String host, int port);
}
