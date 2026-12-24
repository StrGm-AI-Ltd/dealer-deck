package com.strgmai.types;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonIgnoreType;
import java.security.MessageDigest;
import org.jspecify.annotations.Nullable;

/**
 * A key that one of our services accepts or sends (#527): a DECK server's key, DEALER's metrics key, or a client's key.
 * It has at least {@value #MIN_LENGTH} characters. That's a length, not a measure of randomness. A long guessable key
 * still passes, and so does a demo key, which is published in the repository. What keeps a published key off a real
 * deployment is that no key has a default (#413).
 *
 * <p>Unlike a {@link MicroType}, it never shows its value: {@code toString()} hides it, and JSON leaves it out. A
 * configuration record binds its key as text and makes it an {@code ApiKey} in its own constructor, with {@link
 * #fromConfiguration}. So a refused key never reaches Spring Boot's report of a failed start (#534), which prints the
 * value of a property that it couldn't convert.
 *
 * <p>{@link #matches} compares a presented key in constant time. {@code equals} compares two configured keys only, at
 * startup: a presented key always goes through {@code matches}. Client keys stay in the configuration until clients
 * move to DEALER's database (#62), which keeps only a key's hash (D171, D383).
 */
@JsonIgnoreType
public record ApiKey(String value) {
    /** The fewest characters a key may have. {@code openssl rand -hex 32} prints 64. */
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
     * A key that a configuration record bound as text, for its own constructor. Without a value, the property is
     * missing, and {@code missingKeyMessage} says which.
     */
    public static ApiKey fromConfiguration(
            final @Nullable String value,
            final String missingKeyMessage
    ) {
        if (value == null) {
            throw new IllegalArgumentException(missingKeyMessage);
        }
        return new ApiKey(value);
    }

    /**
     * Whether {@code presentedKey} is this key. The comparison takes a time that depends only on this key's length, so
     * its timing tells nothing about how close the presented key is (CWE-208).
     */
    public boolean matches(final @Nullable String presentedKey) {
        return presentedKey != null
                && MessageDigest.isEqual(value.getBytes(UTF_8), presentedKey.getBytes(UTF_8));
    }

    @Override
    public String toString() {
        return "ApiKey[hidden]";
    }
}
