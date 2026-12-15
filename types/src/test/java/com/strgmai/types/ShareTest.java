package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** A share is above 0 and at most 1, and never NaN. */
class ShareTest {
    @Test
    void aShareIsAbove0AndAtMost1() {
        assertThat(new Share(1.0)).isEqualTo(Share.WHOLE);
        assertThat(new Share(0.45)).hasToString("0.45");
        assertThat(new Share(Double.MIN_VALUE).value()).isPositive();
    }

    @Test
    void aShareOutsideItsBoundsOrNaNIsRefused() {
        assertThatThrownBy(() -> new Share(0.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A share must be above 0 and at most 1, not 0.0");
        assertThatThrownBy(() -> new Share(1.01)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Share(-0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Share(Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
