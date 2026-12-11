package com.strgmai.deck.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TokenEstimatesTest {
    @Test
    void fourCharactersMakeATokenAndAnythingMakesAtLeastOne() {
        assertThat(TokenEstimates.fromChars(400)).isEqualTo(100);
        assertThat(TokenEstimates.fromChars(7)).isEqualTo(1);
        assertThat(TokenEstimates.fromChars(0)).isEqualTo(1);
    }
}
