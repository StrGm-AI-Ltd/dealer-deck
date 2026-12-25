package com.strgmai.samples.layers.kept.util;

/** A stateless helper, which no layer holds and every layer but the domain model may use. */
public final class BoardNames {
    private BoardNames() {}

    public static String nameOf(final int boardNumber) {
        return "board-" + boardNumber;
    }
}
