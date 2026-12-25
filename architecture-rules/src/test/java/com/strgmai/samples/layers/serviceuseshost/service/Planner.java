package com.strgmai.samples.layers.serviceuseshost.service;

import com.strgmai.samples.layers.serviceuseshost.host.HostLinks;

/** Breaks the layers: a service uses a host adapter class, not a port. */
public final class Planner {
    public boolean canSplit() {
        return new HostLinks().linkIsUp();
    }
}
