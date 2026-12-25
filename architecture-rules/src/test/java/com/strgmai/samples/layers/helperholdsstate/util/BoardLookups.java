package com.strgmai.samples.layers.helperholdsstate.util;

/** Breaks the layers: a helper that holds state, in a field that isn't static and in one that isn't final. */
public final class BoardLookups {
    private static int lookupCount;
    private final String namePrefix;

    public BoardLookups(final String namePrefix) {
        this.namePrefix = namePrefix;
    }

    public String nameOf(final int boardNumber) {
        lookupCount++;
        return namePrefix + boardNumber;
    }
}
