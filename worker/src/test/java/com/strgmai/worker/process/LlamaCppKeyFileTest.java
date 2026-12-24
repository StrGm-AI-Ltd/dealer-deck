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
 * The inference key file holds the key alone (#528). Without a key, llama-server would answer anyone who reaches its
 * instances. With anything else in the file, llama-server and DECK would disagree on the key.
 */
class LlamaCppKeyFileTest {
    @TempDir
    private Path directory;

    private Path keyFileHolding(final String keyFileContent) throws IOException {
        return Files.writeString(directory.resolve("inference.key"), keyFileContent);
    }

    /** The key alone, with a newline after it or not. */
    @ParameterizedTest
    @ValueSource(strings = {"the-inference-key", "the-inference-key\n"})
    void aFileThatHoldsTheKeyAloneIsTaken(final String keyFileContent) throws IOException {
        final var keyFile = keyFileHolding(keyFileContent);
        assertThatCode(() -> LlamaCppKeyFile.check(keyFile)).doesNotThrowAnyException();
    }

    /**
     * An empty file, a blank one, or a comment alone holds no key that llama-server would check. So does a comment
     * followed by a key after a lone carriage return: llama-server splits at newlines only, so it reads one comment.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "\n",
            "   \n",
            "\t",
            "# the inference key goes here\n",
            "# a comment\rthe-key\r"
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

    /** A comment, a second line, a carriage return or spaces around the key: llama-server and DECK would disagree. */
    @ParameterizedTest
    @ValueSource(strings = {
            "# the boards' inference key\nthe-inference-key\n",
            "the-inference-key\nanother-key\n",
            "the-inference-key\r\n",
            " the-inference-key\n",
            "the-inference-key \n",
            "\nthe-inference-key\n"
    })
    void aFileWithMoreThanTheKeyIsRefused(final String keyFileContent) throws IOException {
        final var keyFile = keyFileHolding(keyFileContent);
        assertThatThrownBy(() -> LlamaCppKeyFile.check(keyFile))
                .isInstanceOf(IOException.class)
                .hasMessage(
                        "The inference key file " + keyFile
                                + " must hold the key alone, on one line: DECK sends its copy whole, as the key"
                );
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
