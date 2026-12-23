package com.strgmai.worker.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.worker.WorkerFixtures;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A worker whose inference key file holds no key doesn't start: llama-server would then check no key, and answer
 * anyone who reaches its instances (#528).
 */
class InferenceKeyFileCheckTest {
    @TempDir
    private Path directory;

    private void startsWithTheKeyFile(final String content) throws Exception {
        Files.writeString(directory.resolve("inference.key"), content);
        new InferenceKeyFileCheck(WorkerFixtures.properties(directory));
    }

    /** An empty file, blank lines and comments hold no key that llama-server would check. */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "\n",
            "   \n\t\n",
            "# the inference key goes here\n",
            "#\n\n# a comment\n"
    })
    void aFileWithoutAKeyStopsTheWorker(final String content) {
        assertThatThrownBy(() -> startsWithTheKeyFile(content))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "The inference key file " + directory.resolve("inference.key")
                                + " holds no key, so llama-server would answer without one"
                );
    }

    /** A key among comments is enough, as llama-server keeps it. */
    @Test
    void aFileWithAKeyLetsTheWorkerStart() {
        final var keyAmongComments = "# the boards' inference key\nthe-inference-key\n";
        assertThatCode(() -> startsWithTheKeyFile(keyAmongComments))
                .doesNotThrowAnyException();
    }

    /** A missing file stops the worker too. */
    @Test
    void aMissingFileStopsTheWorker() {
        assertThatThrownBy(() -> new InferenceKeyFileCheck(WorkerFixtures.properties(directory)))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessage(
                        "The inference key can't be read from " + directory.resolve("inference.key")
                );
    }
}
