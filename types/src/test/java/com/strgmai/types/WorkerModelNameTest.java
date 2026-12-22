package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * As worker.yaml says, a model's name is a short run of safe characters. The name reaches logs and a worker's state
 * file.
 */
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

    /**
     * The check that a caller can make before creating a name. So a name outside the bounds is a case to handle, not a
     * throw.
     */
    @Test
    void whetherAStringCanBeANameIsCheckedWithoutCreatingOne() {
        assertThat(WorkerModelName.isWorkerModelName("qwen3-8b")).isTrue();
        assertThat(WorkerModelName.isWorkerModelName("Qwen/Qwen3-8B")).isFalse();
        assertThat(WorkerModelName.isWorkerModelName("")).isFalse();
        final var tooLong = "q".repeat(WorkerModelName.MAX_LENGTH + 1);
        assertThat(WorkerModelName.isWorkerModelName(tooLong)).isFalse();
    }
}
