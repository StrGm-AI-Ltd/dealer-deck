package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** An amount of memory's bounds and text. Its equality is in {@link MicroTypeEqualityTest}. */
class MemoryBytesTest {
    private static final long SIX_GIB = 6L << 30;

    @Test
    void aPositiveAmountIsMemory() {
        assertThat(new MemoryBytes(1L).value()).isEqualTo(1L);
        assertThat(new MemoryBytes(SIX_GIB)).hasToString("6442450944");
    }

    @Test
    void noMemoryOrLessIsRefused() {
        assertThatThrownBy(() -> new MemoryBytes(0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MemoryBytes(-SIX_GIB))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
