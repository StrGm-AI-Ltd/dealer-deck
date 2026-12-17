package com.strgmai.deck.local.service;

import static com.strgmai.deck.local.service.ModelInstanceLifecycle.pause;
import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** The lifecycle's own helpers; {@code LocalServerTest} drives the lifecycle itself, through the server. */
class ModelInstanceLifecycleTest {

    @Test
    void anInterruptedPauseEndsTheWorkWithTheInterruptRestored() {
        currentThread().interrupt();

        assertThatThrownBy(() -> pause(Duration.ofMinutes(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Interrupted while waiting")
                .hasCauseInstanceOf(InterruptedException.class);
        // clears the interrupt too, so it doesn't reach the next test
        assertThat(Thread.interrupted()).isTrue();
    }
}
