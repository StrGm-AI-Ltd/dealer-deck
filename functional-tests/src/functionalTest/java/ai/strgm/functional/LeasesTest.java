package ai.strgm.functional;

import static ai.strgm.functional.Chats.AGENT_A;
import static ai.strgm.functional.Chats.AGENT_A_KEY;
import static ai.strgm.functional.DealerDeckStack.FAKE;
import static ai.strgm.functional.DealerDeckStack.IDLE_TIMEOUT;
import static ai.strgm.functional.DealerDeckStack.STREAM_MODEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** A session keeps its lease across requests, shares one lease between concurrent requests, and loses it once idle. */
class LeasesTest extends FunctionalTest {
    private static final String STREAM_PROFILE = FAKE + "/" + STREAM_MODEL;

    @Test
    void aSessionKeepsItsLeaseAcrossRequests() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        final var sessionId = newSessionId();
        completeChat(sessionId);
        final var firstLeaseId = DealerState.session(AGENT_A, sessionId).path("lease_id").asString();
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
            final var chats = List.of(executor.submit(() -> completeChat(sessionId)), executor.submit(() -> completeChat(sessionId)));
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

    private static List<ArrivedEvent> completeChat(final String sessionId) throws Exception {
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            return chat.remainingDataEvents();
        }
    }
}
