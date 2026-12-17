package com.strgmai.deck.local.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ShortfallReasonTest {

    @Test
    void aReasonReadsAsItsText() {
        assertThat(new ShortfallReason("worker board-1 gave no reading of its free memory"))
                .hasToString("worker board-1 gave no reading of its free memory");
    }

    @Test
    void aBlankReasonIsRefused() {
        assertThatThrownBy(() -> new ShortfallReason(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A shortfall's reason must not be blank");
    }
}
