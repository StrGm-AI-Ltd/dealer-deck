package com.strgmai.deck.local.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.WorkerModelName;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A worker's models and their files, as its program reports them (#460). */
class WorkerModelFilesTest {
    private static final WorkerModelName QWEN_4 = new WorkerModelName("qwen4-35b-a3b");
    private static final WorkerModelName QWEN_3_6 = new WorkerModelName("qwen3.6-35b-a3b");

    /** A model with its files present is a configured one: a report that says otherwise is refused. */
    @Test
    void aModelWithItsFilesPresentIsAConfiguredOne() {
        assertThatThrownBy(() -> new WorkerModelFiles(Set.of(QWEN_3_6), Set.of(QWEN_4)))
                .isInstanceOf(IllegalArgumentException.class);
        final var modelFiles = new WorkerModelFiles(Set.of(QWEN_3_6, QWEN_4), Set.of(QWEN_4));

        assertThat(modelFiles.modelNamesWithFilesPresent()).containsExactly(QWEN_4);
    }
}
