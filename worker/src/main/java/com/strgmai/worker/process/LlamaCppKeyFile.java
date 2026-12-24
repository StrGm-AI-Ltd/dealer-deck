package com.strgmai.worker.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The inference key file, which the worker hands to llama-server (#528). It holds the key alone, on one line, with an
 * optional newline after it. llama-server splits the file at {@code \n}. It keeps each line that isn't empty and
 * doesn't start with {@code #} (llama.cpp's {@code common/arg.cpp} at b580dc1). With no key, it checks none, so anyone
 * who reaches an instance could use it. DECK sends its copy of the file whole, as the key. So a comment, a second line,
 * a carriage return or spaces around the key would make the two disagree, and every chat would fail.
 */
final class LlamaCppKeyFile {
    private LlamaCppKeyFile() {}

    /** Throws unless {@code keyFile} holds a key alone. Never names the key. */
    static void check(final Path keyFile) throws IOException {
        final String content;
        try {
            content = Files.readString(keyFile);
        } catch (IOException exception) {
            throw new IOException("The inference key can't be read from " + keyFile, exception);
        }
        final var key = content.endsWith("\n")
                ? content.substring(0, content.length() - 1)
                : content;
        if (key.isBlank() || (key.startsWith("#") && !key.contains("\n"))) {
            throw new IOException(
                    "The inference key file " + keyFile
                            + " holds no key, so llama-server would answer without one"
            );
        }
        if (key.contains("\n") || key.contains("\r") || !key.equals(key.strip())) {
            throw new IOException(
                    "The inference key file " + keyFile
                            + " must hold the key alone, on one line: DECK sends its copy whole, as the key"
            );
        }
    }
}
