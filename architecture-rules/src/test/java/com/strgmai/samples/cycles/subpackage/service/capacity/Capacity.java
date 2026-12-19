package com.strgmai.samples.cycles.subpackage.service.capacity;

import com.strgmai.samples.cycles.subpackage.service.Service;

/** Depends back on its parent package. */
public final class Capacity {
    public int value() {
        return Service.one();
    }
}
