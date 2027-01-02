package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/** An API key of our services: long enough, never printed, and compared in constant time (#527). */
class ApiKeyTest {
    private static final String KEY = "0123456789abcdef0123456789abcdef";

    /** A blank or short key never starts a server, and the message never repeats it. */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "                                ",
            "changeme",
            "0123456789abcdef0123456789abcde"
    })
    void aBlankOrShortKeyIsRefused(final String value) {
        assertThatThrownBy(() -> new ApiKey(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "An API key needs at least 32 characters, for example from `openssl rand -hex 32`"
                );
    }

    /** A key that a header can't carry never starts a server, and the message never repeats it (#599). */
    @ParameterizedTest
    @ValueSource(strings = {
            KEY + "\n",
            KEY + "\r\n",
            "0123456789abcdef 0123456789abcdef",
            "0123456789abcdef\t0123456789abcdef",
            "0123456789abcdef0123456789abcdeé"
    })
    void aKeyThatAHeaderCantCarryIsRefused(final String value) {
        assertThatThrownBy(() -> new ApiKey(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "An API key may hold only visible ASCII characters, from ! to ~,"
                                + " with no space, tab or line break"
                );
    }

    /** A header carries each visible ASCII character, from ! (0x21) to ~ (0x7E), and none outside them. */
    @Test
    void onlyVisibleAsciiIsSendable() {
        assertThat(ApiKey.isSendable("!~azAZ09-._+/=")).isTrue();
        assertThat(ApiKey.isSendable(" ")).isFalse();
        assertThat(ApiKey.isSendable("\u007f")).isFalse();
        assertThat(ApiKey.isSendable("é")).isFalse();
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

    /** A record that holds a key is written to JSON without it. */
    @Test
    void aKeyIsNeverWrittenToJson() {
        record Holder(String name, ApiKey key) {}
        final var holder = new Holder("agent-a", new ApiKey(KEY));
        final var json = JsonMapper.builder().build().writeValueAsString(holder);
        assertThat(json).isEqualTo("{\"name\":\"agent-a\"}");
    }

    /** A key bound from configuration: a missing one gets its holder's message, and a short one the rule's. */
    @Test
    void aKeyFromConfigurationIsRefusedWhenMissingOrShort() {
        assertThatThrownBy(() -> ApiKey.fromConfiguration(null, "deck.api-key is missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("deck.api-key is missing");
        assertThatThrownBy(() -> ApiKey.fromConfiguration("changeme", "deck.api-key is missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("An API key needs at least 32 characters");
        assertThat(ApiKey.fromConfiguration(KEY, "deck.api-key is missing").value()).isEqualTo(KEY);
    }

    /** A record that holds a key prints without it, so a key never reaches a log. */
    @Test
    void aKeyIsNeverPrinted() {
        record Holder(String name, ApiKey key) {}
        assertThat(new Holder("agent-a", new ApiKey(KEY)).toString())
                .isEqualTo("Holder[name=agent-a, key=ApiKey[hidden]]");
    }
}
