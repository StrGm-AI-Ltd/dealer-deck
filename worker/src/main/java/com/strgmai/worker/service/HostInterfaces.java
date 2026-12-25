package com.strgmai.worker.service;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.LinkState;

/** The host's network interfaces, as far as the worker's link needs them (D429). */
@FunctionalInterface
public interface HostInterfaces {
    /**
     * Whether another board could reach {@code linkAddress} (D429). It's {@code UP} if it's on an interface that is up
     * and isn't a loopback address. It's {@code DOWN} otherwise, or if the interfaces can't be read. Asked again at
     * each reading, since an interface can go down or come up at any time.
     */
    LinkState linkStateOf(IpAddress linkAddress);
}
