package ai.strgm.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** A client name's documented bounds: 1 to {@link ClientName#MAX_LENGTH} lowercase letters, digits and hyphens. */
class ClientNameTest {
    @Test
    void lowercaseLettersDigitsAndHyphensMakeAName() {
        assertEquals("agent-a", new ClientName("agent-a").value());
        assertEquals("7", new ClientName("7").value());
        assertEquals("vip-2", new ClientName("vip-2").value());
    }

    @Test
    void theLongestNameIsValid() {
        final var longest = "a".repeat(ClientName.MAX_LENGTH);
        assertEquals(longest, new ClientName(longest).value());
    }

    @Test
    void aLongerNameThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ClientName("a".repeat(ClientName.MAX_LENGTH + 1)));
    }

    @Test
    void anEmptyNameThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ClientName(""));
    }

    /** A name is part of a session's reference ({@code agent-a/a-1}), so it can't hold a slash. */
    @Test
    void aNameWithOtherCharactersThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ClientName("agent/a"));
        assertThrows(IllegalArgumentException.class, () -> new ClientName("Agent-A"));
        assertThrows(IllegalArgumentException.class, () -> new ClientName("agent a"));
        assertThrows(IllegalArgumentException.class, () -> new ClientName("agent_a"));
    }

    @Test
    void aNameStartingWithAHyphenThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ClientName("-agent"));
    }
}
