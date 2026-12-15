package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Free memory's bounds and text: a full board has none, which is still an answer (#435's review). */
class FreeMemoryBytesTest {
    private static final long SIX_GIB = 6L << 30;

    @Test
    void noFreeMemoryOrMoreIsFreeMemory() {
        assertThat(new FreeMemoryBytes(0L).value()).isZero();
        assertThat(new FreeMemoryBytes(SIX_GIB)).hasToString("6442450944");
    }

    @Test
    void lessThanNoneIsRefused() {
        assertThatThrownBy(() -> new FreeMemoryBytes(-1L)).isInstanceOf(IllegalArgumentException.class);
    }
}
