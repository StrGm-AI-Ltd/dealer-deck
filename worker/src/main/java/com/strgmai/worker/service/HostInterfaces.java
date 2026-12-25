package com.strgmai.worker.service;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.LinkState;

/** The host's network interfaces, as far as the worker's link needs them (D429). */
@FunctionalInterface
public interface HostInterfaces {
    /**
     * Whether {@code linkAddress} is on an interface that is up: {@code UP} if it is, {@code DOWN} if it isn't, or if
     * the interfaces can't be read. Asked again at each reading, since an interface can go down or come up at any time.
     */
    LinkState linkStateOf(IpAddress linkAddress);
}
