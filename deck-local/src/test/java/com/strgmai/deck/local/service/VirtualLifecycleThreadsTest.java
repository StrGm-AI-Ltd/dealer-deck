package com.strgmai.deck.local.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class VirtualLifecycleThreadsTest {
    private static final Duration WAIT = Duration.ofSeconds(10);

    private final VirtualLifecycleThreads lifecycleThreads = new VirtualLifecycleThreads();

    @Test
    void workRunsOnAVirtualThreadOfItsOwnWithItsName() {
        final var workThread = new CompletableFuture<Thread>();

        lifecycleThreads.start("start-lease-1", () -> workThread.complete(Thread.currentThread()));

        assertThat(workThread).succeedsWithin(WAIT).satisfies(thread -> {
            assertThat(thread.isVirtual()).isTrue();
            assertThat(thread.getName()).isEqualTo("start-lease-1");
            assertThat(thread).isNotSameAs(Thread.currentThread());
        });
    }

    @Test
    void anExceptionThatEndsTheThreadIsLogged(final CapturedOutput output) {
        lifecycleThreads.start("start-lease-2", () -> {
            throw new IllegalStateException("a bug (simulated)");
        });

        await().atMost(WAIT).untilAsserted(() -> assertThat(output.getOut()).contains(
                "Thread start-lease-2 ended with an unexpected error",
                "a bug (simulated)"
        ));
    }
}
