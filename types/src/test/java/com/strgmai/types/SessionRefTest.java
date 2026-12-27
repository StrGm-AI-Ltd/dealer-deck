package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A session's reference names one client's one session, whatever the client's name holds (#566). */
class SessionRefTest {
    @Test
    void aPlainNameKeepsItsReference() {
        assertThat(SessionRef.of(new ClientName("agent-a"), new SessionId("a-1")))
                .isEqualTo(new SessionRef("agent-a/a-1"));
    }

    @Test
    void aSlashInTheClientsNameCantMakeAnotherClientsReference() {
        final var teamsSession = SessionRef.of(new ClientName("team"), new SessionId("a/1"));
        final var teamAsSession = SessionRef.of(new ClientName("team/a"), new SessionId("1"));

        assertThat(teamsSession).isEqualTo(new SessionRef("team/a/1"));
        assertThat(teamAsSession).isEqualTo(new SessionRef("team%2Fa/1"));
    }

    @Test
    void aPercentInTheClientsNameIsEscapedFirst() {
        assertThat(SessionRef.of(new ClientName("team%2Fa"), new SessionId("1")))
                .isEqualTo(new SessionRef("team%252Fa/1"))
                .isNotEqualTo(SessionRef.of(new ClientName("team/a"), new SessionId("1")));
    }
}
