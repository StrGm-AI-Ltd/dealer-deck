package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.IDLE_TIMEOUT;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static com.strgmai.functional.DealerDeckStack.STREAM_PROFILE;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * A session keeps its lease across requests, and its concurrent requests share one lease. Once idle, the session loses
 * its lease. When DECK no longer has the lease, the session gets a new one, unnoticed.
 */
class LeasesTest extends FunctionalTest {
    /** How often a retrying agent sends a request: well within the stack's idle timeout, so the session never idles. */
    private static final Duration AGENT_RETRY_INTERVAL = Duration.ofMillis(500);

    @Test
    void aSessionKeepsItsLeaseAcrossRequests() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        final var sessionId = newSessionId();
        completeChat(sessionId);
        final var firstLeaseId = DealerState.session(AGENT_A, sessionId)
                .path("lease_id")
                .asString();
        completeChat(sessionId);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            final var session = DealerState.session(AGENT_A, sessionId);
            assertThat(session.path("requests").asInt()).isEqualTo(2);
            assertThat(session.path("lease_id").asString()).isEqualTo(firstLeaseId);
        });
        assertThat(DealerState.deckOpenAiLeasesOf(AGENT_A, sessionId)).isEqualTo(1);
    }

    /** #64: two requests that arrive together in a session without a lease get one lease between them. */
    @Test
    void concurrentRequestsInOneSessionShareOneLease() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 5, Duration.ofSeconds(2));
        final var sessionId = newSessionId();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var chats = List.of(
                    executor.submit(() -> completeChat(sessionId)),
                    executor.submit(() -> completeChat(sessionId))
            );
            for (final var chat : chats) {
                assertThat(chat.get().getLast().done()).isTrue();
            }
        }
        assertThat(DealerState.deckOpenAiLeasesOf(AGENT_A, sessionId)).isEqualTo(1);
    }

    @Test
    void anIdleLeaseIsReleased() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        final var sessionId = newSessionId();
        completeChat(sessionId);
        await().atMost(IDLE_TIMEOUT.plusSeconds(3)).untilAsserted(() ->
                assertThat(DealerState.session(AGENT_A, sessionId).path("lease_state").asString()).isEqualTo("released_idle"));
    }

    /**
     * #118: suppose that DECK has ended a lease while the session still holds it. The lease costs the agent nothing:
     * the agent's next request gets a new lease.
     */
    @Test
    void aLeaseDeckHasEndedIsReplacedWithoutTheAgentNoticing() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(50));
        final var sessionId = newSessionId();
        completeChat(sessionId);
        final var lostLeaseId = DealerState.session(AGENT_A, sessionId).path("lease_id").asString();
        assertThat(DealerState.releaseOnDeckOpenAi(lostLeaseId)).isEqualTo(204);
        assertThat(completeChat(sessionId))
                .extracting(ArrivedEvent::data)
                .last()
                .isEqualTo("[DONE]");
        assertTheSessionHoldsANewLease(sessionId, lostLeaseId);
        assertThat(DealerState.session(AGENT_A, sessionId).path("requests").asInt()).isEqualTo(2);
    }

    /**
     * #118 with #103: a DECK restart loses DECK's leases. An agent keeps working through the restart. While DECK is
     * down, the agent's requests fail, but they keep the session from idling. So the session still holds the lost lease
     * when DECK is back. Then the agent's first request completes, on a new lease.
     */
    @Test
    void aDeckRestartCostsTheSessionNoFailedRequestOnceDeckIsBack() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(50));
        final var sessionId = newSessionId();
        completeChat(sessionId);
        final var lostLeaseId = DealerState.session(AGENT_A, sessionId).path("lease_id").asString();
        final var restarted = new AtomicBoolean();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var agent = executor.submit(() -> {
                while (!restarted.get()) {
                    // what these requests get while DECK is down doesn't matter: they keep the session from idling
                    try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
                        chat.status();
                    }
                    Thread.sleep(AGENT_RETRY_INTERVAL);
                }
                return null;
            });
            STACK.restartDeckOpenAi();
            restarted.set(true);
            agent.get(1, MINUTES);
        }
        assertThat(completeChat(sessionId))
                .extracting(ArrivedEvent::data)
                .last()
                .isEqualTo("[DONE]");
        assertTheSessionHoldsANewLease(sessionId, lostLeaseId);
    }

    private static void assertTheSessionHoldsANewLease(
            final String sessionId,
            final String lostLeaseId
    ) {
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            final var session = DealerState.session(AGENT_A, sessionId);
            assertThat(session.path("lease_id").asString()).isNotEqualTo(lostLeaseId);
            assertThat(session.path("lease_state").asString()).isEqualTo("ready");
            assertThat(session.path("in_flight").asInt()).isZero();
        });
    }

    private static List<ArrivedEvent> completeChat(final String sessionId) throws Exception {
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            return chat.remainingDataEvents();
        }
    }
}
