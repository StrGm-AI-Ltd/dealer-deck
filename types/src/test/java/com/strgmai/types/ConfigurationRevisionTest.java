package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** As worker.yaml says, a worker's configuration revision is 12 lowercase hexadecimal digits. */
class ConfigurationRevisionTest {
    @Test
    void aRevisionOfTwelveLowercaseHexadecimalDigitsIsAccepted() {
        assertThat(new ConfigurationRevision("3f9c2a7b1d04").value()).isEqualTo("3f9c2a7b1d04");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "3f9c2a7b1d0",
            "3f9c2a7b1d045",
            "3F9C2A7B1D04",
            "3f9c2a7b1d0g",
            "3f9c2a7b1d0\n"
    })
    void aRevisionInAnyOtherFormIsRefused(final String badRevision) {
        assertThatThrownBy(() -> new ConfigurationRevision(badRevision))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "A worker's configuration revision must be 12 lowercase hexadecimal digits"
                );
    }
}
