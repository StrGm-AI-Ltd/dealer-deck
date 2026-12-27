package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientNameTest {
    /** Upper case, then lower case, gives one form to names that lower case alone keeps apart. */
    @Test
    void aClientNamesCaseFoldedFormIgnoresCase() {
        assertThat(new ClientName("Agent-A").caseFolded()).isEqualTo(new ClientName("agent-a"));
        assertThat(new ClientName("agent-a").caseFolded()).isEqualTo(new ClientName("agent-a"));
        assertThat(new ClientName("straße").caseFolded())
                .isEqualTo(new ClientName("STRASSE").caseFolded());
        assertThat(new ClientName("ΟΔΟΣ").caseFolded())
                .isEqualTo(new ClientName("οδοσ").caseFolded());
    }
}
