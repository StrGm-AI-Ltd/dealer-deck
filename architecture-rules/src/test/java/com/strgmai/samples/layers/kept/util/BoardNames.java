package com.strgmai.samples.layers.kept.util;

/** A stateless helper, which no layer holds and any layer may use. */
public final class BoardNames {
    private BoardNames() {}

    public static String nameOf(final int number) {
        return "board-" + number;
    }
}
