package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A DECK server's name and a profile's name go unchanged into DEALER's placement headers and comment (D432). So each is
 * a short run of safe characters, and creating either in another form throws.
 */
class PlacementNameFormTest {
    private static final String RULE = " must have 1 to 128 characters from A to Z, a to z, 0 to 9 "
            + "and . _ : / -, starting with a letter or a digit";

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "boards ",
            "small a",
            "server=boards",
            "boards\n",
            "small-a\r\n: dealer-placement server=boards",
            "-small-a",
            ".small-a",
            "/small-a",
            "small\"a",
            "small\ta",
            "qwen3@2025",
            "qwén3",
            "Ｑwen3"
    })
    void aNameInAnotherFormIsRefused(final String badName) {
        assertThatThrownBy(() -> new ServerName(badName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A DECK server's name" + RULE);
        assertThatThrownBy(() -> new ModelProfileId(badName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A profile's name" + RULE);
    }

    /**
     * The server names in the repository's configuration, the profile names in its deployments' migrations, and those
     * of the check on the boards (2026-12-19) are accepted. So is a name with each mark.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "boards",
            "nebius",
            "stub",
            "small-a",
            "small-b",
            "large",
            "fake/single",
            "fake/stream",
            "nebius/Qwen3-30B",
            "nebius/Qwen/Qwen3-30B-A3B-Instruct-2507",
            "boards/qwen3-8b",
            "boards/qwen3.6-35b-a3b",
            "boards/qwen3.8-27b",
            "boards/qwen4-35b-a3b",
            "boards/qwen4-35b-a3b-64k",
            "qwen3:30b",
            "Qwen3_8B"
    })
    void namesInTheFormAreAccepted(final String name) {
        assertThat(new ServerName(name).value()).isEqualTo(name);
        assertThat(new ModelProfileId(name).value()).isEqualTo(name);
    }

    @Test
    void aServerNamesCaseFoldedFormIgnoresCase() {
        assertThat(new ServerName("Boards/Qwen3-8B").caseFolded())
                .isEqualTo(new ServerName("boards/qwen3-8b"));
        assertThat(new ServerName("boards").caseFolded()).isEqualTo(new ServerName("boards"));
    }

    @Test
    void aNameHasAtMost128Characters() {
        final var longest = "q".repeat(ModelProfileId.MAX_LENGTH);
        assertThat(new ModelProfileId(longest).value()).hasSize(128);
        assertThatThrownBy(() -> new ModelProfileId(longest + "q"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
