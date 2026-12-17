package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.FAKE;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #115: each event reaches the client when it's produced, not all at once when the stream ends. */
class StreamingTest extends FunctionalTest {
    private static final String STREAM_PROFILE = "%s/%s".formatted(FAKE, STREAM_MODEL);

    @Test
    void eventsThroughTheOpenAiCompatibleDeckArriveAsTheProviderSendsThem() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 10, Duration.ofSeconds(3));
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            assertThat(chat.header("X-Dealer-Server")).isEqualTo(FAKE);
            assertThat(chat.header("X-Dealer-Profile")).isEqualTo(STREAM_PROFILE);
            final var dataEvents = chat.remainingDataEvents();
            assertThat(dataEvents.getLast().done()).isTrue();
            assertThat(spread(dataEvents)).isGreaterThan(Duration.ofSeconds(2));
        }
    }

    @Test
    void eventsThroughTheStubArriveAsTheStubGeneratesThem() throws Exception {
        // 40 tokens at the stub's 40 tokens a second, for a short prompt on a small profile
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), "small-a", false, 40)) {
            assertThat(chat.status()).isEqualTo(200);
            assertThat(chat.header("X-Dealer-Server")).isEqualTo("stub");
            final var dataEvents = chat.remainingDataEvents();
            assertThat(dataEvents.getLast().done()).isTrue();
            assertThat(spread(dataEvents)).isGreaterThan(Duration.ofMillis(500));
        }
    }

    /** The time from the first event to the last. */
    private static Duration spread(final List<ArrivedEvent> events) {
        return events.getLast().arrivedAfter().minus(events.getFirst().arrivedAfter());
    }
}
