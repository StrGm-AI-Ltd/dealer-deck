package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static com.strgmai.functional.DealerDeckStack.STREAM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * A client that goes away ends its request. Then the request no longer holds the client's lease, so the lease can idle
 * out or be evicted.
 */
class DisconnectTest extends FunctionalTest {
    /**
     * How long DEALER may take to notice a client that left. Each hop between the client and DEALER notices only when
     * it writes. The client's connection also crosses Docker's port forwarding. Mid-stream, events come every 0.4 s.
     * While the provider is silent, keep-alives come once a second (4.1 s measured), far sooner than the silence ends.
     */
    private static final Duration NOTICE_TIMEOUT_MID_STREAM = Duration.ofSeconds(4);
    private static final Duration NOTICE_TIMEOUT_SILENT = Duration.ofSeconds(8);
    private static final Duration PROVIDER_SILENCE = Duration.ofSeconds(30);

    @Test
    void aClientThatLeavesMidStreamEndsItsRequest() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 20, Duration.ofSeconds(10));
        final var sessionId = newSessionId();
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            assertThat(chat.nextDataEvent()).isNotNull();
            assertThat(chat.nextDataEvent()).isNotNull();
            assertThat(inFlight(sessionId)).isEqualTo(1);
        }
        await()
                .atMost(NOTICE_TIMEOUT_MID_STREAM)
                .untilAsserted(() -> assertThat(inFlight(sessionId)).isZero());
    }

    @Test
    void aClientThatLeavesWhileTheProviderIsSilentEndsItsRequest() throws Exception {
        ProviderStubs.streamsAfter(STREAM_MODEL, PROVIDER_SILENCE);
        final var sessionId = newSessionId();
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            final var firstEvent = chat.nextEvent();
            assertThat(firstEvent).isNotNull();
            assertThat(firstEvent.keepAlive()).isTrue();
        }
        await()
                .atMost(NOTICE_TIMEOUT_SILENT)
                .untilAsserted(() -> assertThat(inFlight(sessionId)).isZero());
    }

    private static int inFlight(final String sessionId) {
        return DealerState.session(AGENT_A, sessionId).path("in_flight").asInt();
    }
}
