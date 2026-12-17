package com.strgmai.samples.cycles.broken.beta;

import com.strgmai.samples.cycles.broken.alpha.Alpha;

/** Depends back on alpha. */
public final class Beta {
    public int value() {
        return Alpha.one();
    }
}
