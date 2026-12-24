package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.KEEP_ALIVE_INTERVAL;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static com.strgmai.functional.DealerDeckStack.STREAM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * While DECK sends nothing, DEALER writes keep-alive comments, which server-sent event (SSE) clients ignore. The first
 * keep-alive comment sends the 200.
 */
class KeepAliveTest extends FunctionalTest {
    @Test
    void dealerKeepsTheStreamAliveWhileTheProviderIsSilent() throws Exception {
        // long enough for two keep-alives, even when a busy machine writes them late (#539)
        ProviderStubs.streamsAfter(STREAM_MODEL, KEEP_ALIVE_INTERVAL.multipliedBy(8));
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            final var events = chat.remainingEvents();
            assertThat(events.stream().takeWhile(ArrivedEvent::keepAlive).count())
                    .isGreaterThanOrEqualTo(2);
            assertThat(events.getLast().done()).isTrue();
        }
    }
}
