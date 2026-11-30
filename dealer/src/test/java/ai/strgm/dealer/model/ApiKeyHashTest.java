package ai.strgm.dealer.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** An API key's SHA-256 hash, as DEALER keeps it instead of the key. */
class ApiKeyHashTest {
    /** SHA-256 of "abc", from FIPS 180-2's examples. */
    private static final String ABC_SHA_256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void aKeysHashIsItsSha256InLowercaseHexadecimal() {
        assertThat(ApiKeyHash.of("abc").value()).isEqualTo(ABC_SHA_256);
    }

    @Test
    void twoKeysHaveTwoHashesAndOneKeyAlwaysTheSame() {
        assertThat(ApiKeyHash.of("dk_one")).isEqualTo(ApiKeyHash.of("dk_one")).isNotEqualTo(ApiKeyHash.of("dk_two"));
    }

    @Test
    void theHashsBytesAreWhatTheDatabaseStores() {
        final var apiKeyHash = ApiKeyHash.of("abc");
        assertThat(apiKeyHash.bytes()).hasSize(32);
        assertThat(ApiKeyHash.fromBytes(apiKeyHash.bytes())).isEqualTo(apiKeyHash);
    }

    @Test
    void aValueThatIsntASha256InLowercaseHexadecimalThrows() {
        assertThatThrownBy(() -> new ApiKeyHash("abc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ApiKeyHash(ABC_SHA_256.toUpperCase())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ApiKeyHash(ABC_SHA_256 + "0")).isInstanceOf(IllegalArgumentException.class);
    }
}
