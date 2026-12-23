package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * As worker.yaml says, a worker's configuration revision is an opaque token of 1 to 64 safe characters. Its form is the
 * worker's own choice, and the token reaches DECK's logs.
 */
class ConfigurationRevisionTest {
    @ParameterizedTest
    @ValueSource(strings = {"3f9c2a7b1d04", "v2.sha256-AbC_09", "x"})
    void aTokenOfSafeCharactersIsAccepted(final String revision) {
        assertThat(new ConfigurationRevision(revision).value()).isEqualTo(revision);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "3f9c 2a7b",
            "3f9c2a7b1d04\n",
            "3f9c2a7b1d04\r\nforged line",
            "sha256/3f9c"
    })
    void aBlankTokenOrOneWithOtherCharactersIsRefused(final String badRevision) {
        assertThatThrownBy(() -> new ConfigurationRevision(badRevision))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "A worker's configuration revision must have 1 to 64 letters, digits, dots, underscores or "
                                + "hyphens"
                );
    }

    @ParameterizedTest
    @ValueSource(ints = {ConfigurationRevision.MAX_LENGTH, ConfigurationRevision.MAX_LENGTH + 1})
    void aTokenHasAtMost64Characters(final int length) {
        final var revision = "a".repeat(length);
        if (length <= ConfigurationRevision.MAX_LENGTH) {
            assertThat(new ConfigurationRevision(revision).value()).hasSize(length);
        } else {
            assertThatThrownBy(() -> new ConfigurationRevision(revision))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
