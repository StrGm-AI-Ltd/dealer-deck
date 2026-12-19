package com.strgmai.samples.cycles.subpackagekept.service;

import com.strgmai.samples.cycles.subpackagekept.service.capacity.Capacity;

/** Depends on its own subpackage, which doesn't depend back: no cycle. */
public final class Service {
    public int value() {
        return new Capacity().value();
    }
}
