package com.strgmai.samples.cycles.broken.alpha;

import com.strgmai.samples.cycles.broken.beta.Beta;

/** Depends on beta, which depends back: a cycle. */
public final class Alpha {
    public int value() {
        return new Beta().value();
    }

    public static int one() {
        return 1;
    }
}
