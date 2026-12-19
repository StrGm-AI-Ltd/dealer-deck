package com.strgmai.samples.cycles.subpackage.service;

import com.strgmai.samples.cycles.subpackage.service.capacity.Capacity;

/** Depends on its own subpackage, which depends back: a cycle between a package and its subpackage. */
public final class Service {
    public int value() {
        return new Capacity().value();
    }

    public static int one() {
        return 1;
    }
}
