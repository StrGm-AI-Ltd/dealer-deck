package com.strgmai.worker.service;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InstanceRole;

/** Whether a starting inference server is ready. */
public interface ReadinessProbe {
    boolean isReady(InstanceRole role, IpAddress host, int port);
}
