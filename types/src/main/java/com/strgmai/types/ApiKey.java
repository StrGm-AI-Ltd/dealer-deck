package com.strgmai.types;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import java.security.MessageDigest;
import org.jspecify.annotations.Nullable;

/**
 * A key that one of our services accepts or sends (#527): a DECK server's key, DEALER's metrics key, or a client's key.
 * It has at least {@value #MIN_LENGTH} characters, so a guessable key such as {@code changeme} never starts a server.
 *
 * <p>Unlike a {@link MicroType}, it isn't serialized as its value, and its {@code toString()} hides the value. So a key
 * reaches no log, no JSON and no error message (§15.22), even inside a record that holds it. {@link #matches} compares
 * a presented key in constant time.
 */
public record ApiKey(String value) {
    /** The fewest characters a key may have: 32 characters of hex, from {@code openssl rand -hex 16}, or more. */
    public static final int MIN_LENGTH = 32;

    public ApiKey {
        requireNonNull(value, "value");
        if (value.isBlank() || value.length() < MIN_LENGTH) {
            throw new IllegalArgumentException(
                    "An API key needs at least " + MIN_LENGTH + " characters, for example from `openssl rand -hex 32`"
            );
        }
    }

    /**
     * Whether {@code presented} is this key. The comparison takes a time that depends only on this key's length, so
     * its timing tells nothing about the presented key's closeness (CWE-208).
     */
    public boolean matches(final @Nullable String presented) {
        return presented != null
                && MessageDigest.isEqual(value.getBytes(UTF_8), presented.getBytes(UTF_8));
    }

    @Override
    public String toString() {
        return "ApiKey[hidden]";
    }
}
