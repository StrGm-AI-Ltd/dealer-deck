package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An API key of our services: long enough, never printed, and compared in constant time (#527). */
class ApiKeyTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";

    /** A blank, short or guessable key never starts a server, and the message never repeats it. */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "                                ",
            "changeme",
            "0123456789abcdef0123456789abcde"
    })
    void aKeyShorterThan32CharactersIsRefused(final String value) {
        assertThatThrownBy(() -> new ApiKey(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "An API key needs at least 32 characters, for example from `openssl rand -hex 32`"
                );
    }

    @Test
    void aKeyOf32CharactersIsTaken() {
        assertThat(new ApiKey(KEY).value()).isEqualTo(KEY);
    }

    /** Only the same key matches: not a longer one, a shorter one, a missing one or one in another case. */
    @Test
    void onlyTheSameKeyMatches() {
        final var apiKey = new ApiKey(KEY);
        assertThat(apiKey.matches(KEY)).isTrue();
        assertThat(apiKey.matches(KEY + "0")).isFalse();
        assertThat(apiKey.matches(KEY.substring(1))).isFalse();
        assertThat(apiKey.matches(KEY.toUpperCase(Locale.ROOT))).isFalse();
        assertThat(apiKey.matches("")).isFalse();
        assertThat(apiKey.matches(null)).isFalse();
    }

    /** A record that holds a key prints without it, so a key never reaches a log. */
    @Test
    void aKeyIsNeverPrinted() {
        record Holder(String name, ApiKey key) {}
        assertThat(new Holder("agent-a", new ApiKey(KEY)).toString())
                .isEqualTo("Holder[name=agent-a, key=ApiKey[hidden]]");
    }
}
