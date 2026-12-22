package com.strgmai.deck;

import com.strgmai.types.MemoryBytes;

/** Amounts of memory for tests, in gibibytes: the unit that boards and models are sized in. */
public final class TestMemory {
    private static final int BITS_PER_GIBIBYTE = 30;

    private TestMemory() {
    }

    /** {@code gibibytes} GiB: {@code gib(6)} for a 6 GiB model. */
    public static MemoryBytes gib(final long gibibytes) {
        return new MemoryBytes(gibibytes << BITS_PER_GIBIBYTE);
    }
}
