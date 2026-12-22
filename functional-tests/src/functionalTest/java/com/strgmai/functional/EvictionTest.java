package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.Chats.VIP;
import static com.strgmai.functional.Chats.VIP_KEY;
import static com.strgmai.functional.DealerDeckStack.FAKE;
import static com.strgmai.functional.DealerDeckStack.SINGLE_LEASE_MODEL;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * A higher-priority client evicts a lower-priority client's lease. The eviction happens only once the requests in
 * flight on the lease have ended. A stream that's under way runs to its end.
 */
class EvictionTest extends FunctionalTest {
    private static final String SINGLE_LEASE_PROFILE = FAKE + "/" + SINGLE_LEASE_MODEL;

    @Test
    void aHigherPriorityClientGetsTheLeaseOnceTheVictimsStreamEnds() throws Exception {
        ProviderStubs.streams(SINGLE_LEASE_MODEL, 10, Duration.ofSeconds(4));
        final var victimSessionId = newSessionId();
        final var vipSessionId = newSessionId();
        try (var victimChat = Chats.open(AGENT_A_KEY, victimSessionId, SINGLE_LEASE_PROFILE, false, 50);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(victimChat.nextDataEvent()).isNotNull();
            final var vipChat = executor.submit(() -> completeChat(vipSessionId));
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                final var victim = DealerState.session(AGENT_A, victimSessionId);
                assertThat(victim.path("lease_state").asString()).isEqualTo("evicting");
                assertThat(victim.path("in_flight").asInt()).isEqualTo(1);
            });
            assertThat(victimChat.remainingDataEvents().getLast().done()).isTrue();
            assertThat(vipChat.get(30, SECONDS).getLast().done()).isTrue();
        }
        assertThat(DealerState.session(AGENT_A, victimSessionId).path("lease_state").asString())
                .isEqualTo("evicted");
        assertThat(DealerState.dealerState().path("evictions").valueStream())
                .anyMatch(eviction -> eviction.path("victim_session").asString().equals(victimSessionId)
                        && eviction.path("by_client").asString().equals(VIP));
    }

    private static List<ArrivedEvent> completeChat(final String sessionId) throws Exception {
        try (var chat = Chats.open(VIP_KEY, sessionId, SINGLE_LEASE_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            return chat.remainingDataEvents();
        }
    }
}
