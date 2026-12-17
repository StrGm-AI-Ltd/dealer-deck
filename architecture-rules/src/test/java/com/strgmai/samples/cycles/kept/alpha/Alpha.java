package com.strgmai.samples.cycles.kept.alpha;

import com.strgmai.samples.cycles.kept.beta.Beta;

/** Depends on beta, which doesn't depend back. */
public final class Alpha {
    public int value() {
        return new Beta().value();
    }
}
