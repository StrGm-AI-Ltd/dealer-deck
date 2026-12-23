package com.strgmai.worker.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * llama.cpp's rule for the inference key file, which the worker hands to llama-server (#528). llama-server splits the
 * file at {@code \n} only. It keeps a line as a key when the line isn't empty and doesn't start with {@code #}
 * (llama.cpp's {@code common/arg.cpp} at b580dc1). With no key, it checks none, so anyone who reaches an instance could
 * use it. Here a line of spaces counts as no key either.
 */
final class LlamaCppKeyFile {
    private LlamaCppKeyFile() {}

    /** Throws unless {@code keyFile} holds a key that llama-server would check. Never names the key. */
    static void check(final Path keyFile) throws IOException {
        final String content;
        try {
            content = Files.readString(keyFile);
        } catch (IOException exception) {
            throw new IOException("The inference key can't be read from " + keyFile, exception);
        }
        final var holdsAKey = Arrays.stream(content.split("\n"))
                .anyMatch(LlamaCppKeyFile::isAKey);
        if (!holdsAKey) {
            throw new IOException(
                    "The inference key file " + keyFile
                            + " holds no key, so llama-server would answer without one"
            );
        }
    }

    private static boolean isAKey(final String line) {
        return !line.isBlank() && !line.startsWith("#");
    }
}
