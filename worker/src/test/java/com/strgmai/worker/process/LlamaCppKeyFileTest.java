package com.strgmai.worker.process;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An inference key file without a key that llama-server would check is refused: llama-server would then answer anyone
 * who reaches its instances (#528).
 */
class LlamaCppKeyFileTest {
    @TempDir
    private Path directory;

    private Path keyFileHolding(final String keyFileContent) throws IOException {
        return Files.writeString(directory.resolve("inference.key"), keyFileContent);
    }

    /**
     * An empty file, blank lines and comments hold no key. Neither does a comment followed by a key after a lone
     * carriage return. llama-server splits lines at newlines only, so it reads that whole file as one comment.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "\n",
            "   \n\t\n",
            "# the inference key goes here\n",
            "#\n\n# a comment\n",
            "# a comment\rthe-inference-key\r"
    })
    void aFileWithoutAKeyIsRefused(final String keyFileContent) throws IOException {
        final var keyFile = keyFileHolding(keyFileContent);
        assertThatThrownBy(() -> LlamaCppKeyFile.check(keyFile))
                .isInstanceOf(IOException.class)
                .hasMessage(
                        "The inference key file " + keyFile
                                + " holds no key, so llama-server would answer without one"
                );
    }

    /** A key among comments is enough, as llama-server keeps it. */
    @Test
    void aFileWithAKeyIsTaken() throws IOException {
        final var keyFile = keyFileHolding("# the boards' inference key\nthe-inference-key\n");
        assertThatCode(() -> LlamaCppKeyFile.check(keyFile)).doesNotThrowAnyException();
    }

    /** A missing file, or one that isn't text, is refused with its path. */
    @Test
    void aFileThatCantBeReadIsRefused() throws IOException {
        final var missingFile = directory.resolve("inference.key");
        assertThatThrownBy(() -> LlamaCppKeyFile.check(missingFile))
                .isInstanceOf(IOException.class)
                .hasMessage("The inference key can't be read from " + missingFile)
                .hasCauseInstanceOf(NoSuchFileException.class);
        final var notUtf8 = new byte[] {(byte) 0xE9, 'k', 'e', 'y', '\n'};
        final var binaryFile = Files.write(missingFile, notUtf8);
        assertThatThrownBy(() -> LlamaCppKeyFile.check(binaryFile))
                .isInstanceOf(IOException.class)
                .hasMessage("The inference key can't be read from " + binaryFile);
    }
}
