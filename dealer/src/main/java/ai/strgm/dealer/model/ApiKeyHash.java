package ai.strgm.dealer.model;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The SHA-256 hash of a client's API key: what DEALER keeps, and looks a client up by, never the key itself. A key is a
 * long random string, so a fast hash is enough to keep it from being read back. {@code value} is the hash in lowercase
 * hexadecimal; creating one otherwise throws.
 */
public record ApiKeyHash(String value) {
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern SHA_256_HEX = Pattern.compile("[0-9a-f]{64}");

    public ApiKeyHash {
        requireNonNull(value, "value");
        if (!SHA_256_HEX.matcher(value).matches()) {
            throw new IllegalArgumentException("An API key's hash is 64 lowercase hexadecimal digits");
        }
    }

    /** The hash of an API key. */
    public static ApiKeyHash of(final String apiKey) {
        try {
            return fromBytes(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            // MessageDigest's contract: every Java platform implements SHA-256
            throw new IllegalStateException("This Java platform has no SHA-256", exception);
        }
    }

    /** The hash, as the database stores it. */
    public static ApiKeyHash fromBytes(final byte[] bytes) {
        return new ApiKeyHash(HEX.formatHex(bytes));
    }

    /** The hash's bytes, as the database stores them. */
    public byte[] bytes() {
        return HEX.parseHex(value);
    }
}
