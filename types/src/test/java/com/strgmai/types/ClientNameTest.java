package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientNameTest {
    @Test
    void aClientNamesCaseFoldedFormIgnoresCase() {
        assertThat(new ClientName("Agent-A").caseFolded()).isEqualTo(new ClientName("agent-a"));
        assertThat(new ClientName("agent-a").caseFolded()).isEqualTo(new ClientName("agent-a"));
    }
}
