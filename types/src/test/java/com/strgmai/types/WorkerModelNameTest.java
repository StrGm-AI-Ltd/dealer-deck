package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A model's name is a short run of safe characters, as worker.yaml says: it reaches logs and a worker's state file. */
class WorkerModelNameTest {
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "qwen3-8b\n", "qwen3-8b\r\nforged line", "qwen/qwen3-8b", "qwen 3"})
    void aBlankNameOrOneWithOtherCharactersIsRefused(final String badName) {
        assertThatThrownBy(() -> new WorkerModelName(badName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A worker's model name must have 1 to 128 letters, digits, dots, underscores or hyphens");
    }

    @Test
    void aNameHasAtMost128Characters() {
        assertThat(new WorkerModelName("q".repeat(WorkerModelName.MAX_LENGTH)).value()).hasSize(128);
        assertThatThrownBy(() -> new WorkerModelName("q".repeat(WorkerModelName.MAX_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qwen3-8b", "qwen3.8-27b", "qwen4-35b-a3b", "Qwen3_8B"})
    void theBoardsModelNamesAreAccepted(final String name) {
        assertThat(new WorkerModelName(name).value()).isEqualTo(name);
    }
}
