package com.strgmai.worker.security;

import com.strgmai.worker.config.WorkerProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import org.springframework.stereotype.Component;

/**
 * The key that the worker's main instances answer to, checked when the worker starts (#528). The worker hands its file
 * to llama-server ({@code --api-key-file}). llama-server keeps only the lines that aren't empty and don't start with
 * {@code #}. With no such line, it checks no key at all, so anyone who reaches an instance could use it. So the worker
 * doesn't start unless the file holds a key.
 */
@Component
public class InferenceKeyFileCheck {
    public InferenceKeyFileCheck(final WorkerProperties properties) {
        final var keyFile = properties.inferenceKeyFile();
        final boolean holdsAKey;
        try (var lines = Files.lines(keyFile)) {
            holdsAKey = lines.anyMatch(InferenceKeyFileCheck::isAKey);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The inference key can't be read from " + keyFile,
                    exception
            );
        }
        if (!holdsAKey) {
            throw new IllegalStateException(
                    "The inference key file " + keyFile + " holds no key, so llama-server would answer without one"
            );
        }
    }

    /** A line that llama-server keeps as a key, and that isn't only spaces: a key of spaces is no key. */
    private static boolean isAKey(final String line) {
        return !line.isBlank() && !line.startsWith("#");
    }
}
