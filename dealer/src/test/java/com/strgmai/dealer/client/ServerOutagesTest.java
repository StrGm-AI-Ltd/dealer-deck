package com.strgmai.dealer.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.exception.DeckResponseException;
import com.strgmai.types.ServerName;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.ResourceAccessException;

/**
 * The outages of the DECK servers (D430): what starts one, what ends one, and how long lease calls wait. Each test
 * passes the time in, so each step happens at a known moment.
 */
@ExtendWith(OutputCaptureExtension.class)
class ServerOutagesTest {
    private static final ServerName BOARDS = new ServerName("boards");
    private static final Instant FIRST_FAILURE = Instant.parse("2026-12-25T10:00:00Z");
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);
    private static final DeckConnectionException REFUSED = new DeckConnectionException(
            "http://deck-local:8084",
            new ResourceAccessException("Connection refused")
    );
    private static final String START_LINE = "DECK server boards can't be reached;";
    private static final String END_LINE = "DECK server boards is reachable again";

    private final ServerOutages serverOutages = new ServerOutages(FIRST_BACKOFF, MAX_BACKOFF);

    private static Instant at(final long millisAfterTheFirstFailure) {
        return FIRST_FAILURE.plusMillis(millisAfterTheFirstFailure);
    }

    private static int occurrences(final CapturedOutput output, final String text) {
        return output.getOut().split(Pattern.quote(text), -1).length - 1;
    }

    /**
     * The refresh sees the outage first, and a lease call fails too. The refresh logs the start. A refresh that the
     * server answers then ends the outage, though the lease calls' wait still runs, and logs the end with its length.
     */
    @Test
    void aRefreshThatAnswersAfterAFailedRefreshEndsTheOutage(final CapturedOutput output) {
        serverOutages.recordRefreshFailure(BOARDS, REFUSED, at(0));
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(200));
        assertThat(serverOutages.reachable(BOARDS)).isFalse();
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(500))).contains(at(1200));
        serverOutages.recordRefreshedProfiles(BOARDS, at(600));
        assertThat(serverOutages.reachable(BOARDS)).isTrue();
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(600))).isEmpty();
        assertThat(occurrences(output, START_LINE)).isEqualTo(1);
        assertThat(output.getOut())
                .contains(START_LINE + " keeping the profiles it last offered")
                .contains(END_LINE + ", after an outage of 600 ms");
    }

    /**
     * A lease call sees the outage first, and the refresh fails too. The lease call logs the start. A lease call that
     * the server answers ends the outage, and logs the end once.
     */
    @Test
    void aLeaseCallThatTheServerAnswersEndsTheOutage(final CapturedOutput output) {
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(0));
        serverOutages.recordRefreshFailure(BOARDS, REFUSED, at(300));
        serverOutages.recordLeaseCallAnswer(BOARDS, at(1000));
        serverOutages.recordLeaseCallAnswer(BOARDS, at(1100));
        assertThat(serverOutages.reachable(BOARDS)).isTrue();
        assertThat(occurrences(output, START_LINE)).isEqualTo(1);
        assertThat(output.getOut())
                .contains(START_LINE + " DEALER asks it for a lease again in 1000 ms");
        assertThat(occurrences(output, END_LINE)).isEqualTo(1);
    }

    /**
     * A lease call sees a short drop, and the refresh never fails. A refresh that answers while the wait runs leaves
     * the outage. One that answers once the wait has run out ends it, so the next outage is logged again (#552's
     * review).
     */
    @Test
    void aRefreshThatAnswersEndsAnOutageOnceTheWaitHasRunOut(final CapturedOutput output) {
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(0));
        serverOutages.recordRefreshedProfiles(BOARDS, at(500));
        assertThat(serverOutages.reachable(BOARDS)).isFalse();
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(500))).contains(at(1000));
        serverOutages.recordRefreshedProfiles(BOARDS, at(1000));
        assertThat(serverOutages.reachable(BOARDS)).isTrue();
        final var fourHoursLater = at(Duration.ofHours(4).toMillis());
        serverOutages.recordRefreshFailure(BOARDS, REFUSED, fourHoursLater);
        assertThat(occurrences(output, START_LINE)).isEqualTo(2);
        assertThat(output.getOut()).contains(END_LINE + ", after an outage of 1000 ms");
    }

    /**
     * Each lease call that can't connect doubles the wait, up to the maximum. A refresh that fails doesn't change the
     * wait. In an outage that a refresh started, the first failed lease call waits the first backoff.
     */
    @Test
    void eachLeaseCallThatCantConnectDoublesTheWait() {
        serverOutages.recordRefreshFailure(BOARDS, REFUSED, at(0));
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(100));
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(100))).contains(at(1100));
        serverOutages.recordRefreshFailure(BOARDS, REFUSED, at(600));
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(600))).contains(at(1100));
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(1100));
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(1100))).contains(at(3100));
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(3100));
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(3100))).contains(at(7100));
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(7100))).isEmpty();
    }

    /**
     * DECK answers a refresh with an error. That isn't an outage, so the server can still be reached, and lease calls
     * don't wait. A run of such answers is logged once, and its end once. The answer ends an outage as any refresh's
     * answer does.
     */
    @Test
    void aRefreshThatDeckAnswersWithAnErrorIsntAnOutage(final CapturedOutput output) {
        final var deckError = new DeckResponseException(500, "{}");
        serverOutages.recordRefreshError(BOARDS, deckError, at(0));
        serverOutages.recordRefreshError(BOARDS, deckError, at(1000));
        assertThat(serverOutages.reachable(BOARDS)).isTrue();
        assertThat(serverOutages.leaseCallsWaitUntil(BOARDS, at(1000))).isEmpty();
        final var errorLine = "DECK server boards answered its profile refresh with an error, "
                + "or with a list that DEALER can't read;";
        assertThat(occurrences(output, errorLine)).isEqualTo(1);
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(2000));
        serverOutages.recordRefreshError(BOARDS, deckError, at(3000));
        assertThat(serverOutages.reachable(BOARDS)).isTrue();
        serverOutages.recordRefreshedProfiles(BOARDS, at(4000));
        serverOutages.recordRefreshedProfiles(BOARDS, at(5000));
        final var againLine = "DECK server boards answers its profile refresh again";
        assertThat(occurrences(output, againLine)).isEqualTo(1);
        assertThat(occurrences(output, END_LINE)).isEqualTo(1);
    }

    /** A server's outage is its own: another server stays reachable, and its lease calls don't wait. */
    @Test
    void anOutageIsOneServers() {
        final var nebius = new ServerName("nebius");
        serverOutages.recordLeaseCallFailure(BOARDS, REFUSED, at(0));
        assertThat(serverOutages.reachable(nebius)).isTrue();
        assertThat(serverOutages.leaseCallsWaitUntil(nebius, at(0))).isEmpty();
    }
}
