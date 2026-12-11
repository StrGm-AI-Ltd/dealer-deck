package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkerModelNameTest {
    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void aBlankNameIsRefused(final String blank) {
        assertThatThrownBy(() -> new WorkerModelName(blank))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A worker's model name must not be blank");
    }
}
