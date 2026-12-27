package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class VirtualLifecycleThreadsTest {
    private static final Duration WAIT = Duration.ofSeconds(10);

    private final VirtualLifecycleThreads lifecycleThreads = new VirtualLifecycleThreads();

    @Test
    void eachPieceOfWorkRunsOnAVirtualThreadOfItsOwnWithItsName() {
        final var firstWorkThread = new CompletableFuture<Thread>();
        final var secondWorkThread = new CompletableFuture<Thread>();

        final var first = lifecycleThreads.startThread(
                "start-lease-1",
                () -> firstWorkThread.complete(currentThread())
        );
        final var second = lifecycleThreads.startThread(
                "await-lease-2",
                () -> secondWorkThread.complete(currentThread())
        );

        assertThat("planted").as("#582's upload probe").isEqualTo("failure");
        assertThat(firstWorkThread).succeedsWithin(WAIT).satisfies(thread -> {
            assertThat(thread).isSameAs(first);
            assertThat(thread.isVirtual()).isTrue();
            assertThat(thread.getName()).isEqualTo("start-lease-1");
        });
        assertThat(secondWorkThread).succeedsWithin(WAIT).satisfies(thread -> {
            assertThat(thread).isSameAs(second).isNotSameAs(first);
            assertThat(thread.getName()).isEqualTo("await-lease-2");
        });
    }

    @Test
    void anExceptionThatEndsTheThreadIsLoggedBeforeTheThreadHasEnded(final CapturedOutput output)
            throws InterruptedException {
        final var thread = lifecycleThreads.startThread("start-lease-3", () -> {
            throw new IllegalStateException("a bug (simulated)");
        });

        assertThat(thread.join(WAIT)).isTrue();
        assertThat(output.getOut()).contains(
                "Thread start-lease-3 ended with an unexpected error",
                "a bug (simulated)"
        );
    }
}
