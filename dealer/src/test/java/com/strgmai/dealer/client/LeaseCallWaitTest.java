package com.strgmai.dealer.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** How long DEALER waits before its next lease call to a server that it couldn't reach (D430). */
class LeaseCallWaitTest {
    private static final Instant FIRST_FAILURE = Instant.parse("2026-12-25T10:00:00Z");
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    @Test
    void theFirstFailureWaitsTheFirstBackoff() {
        final var leaseCallWait = LeaseCallWait.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(leaseCallWait.backoff()).isEqualTo(FIRST_BACKOFF);
        assertThat(leaseCallWait.retryAt()).isEqualTo(FIRST_FAILURE.plus(FIRST_BACKOFF));
    }

    /** Each further failure doubles the wait, counted from that failure, until the wait reaches the maximum. */
    @Test
    void eachFurtherFailureDoublesTheWaitUpToTheMaximum() {
        final var expectedBackoffSeconds = List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L);
        final var backoffSeconds = Stream.iterate(
                        LeaseCallWait.first(FIRST_FAILURE, FIRST_BACKOFF),
                        leaseCallWait -> leaseCallWait.next(leaseCallWait.retryAt(), MAX_BACKOFF)
                )
                .limit(expectedBackoffSeconds.size())
                .map(LeaseCallWait::backoff)
                .map(Duration::toSeconds)
                .toList();
        assertThat(backoffSeconds).isEqualTo(expectedBackoffSeconds);
        final var failureAt = FIRST_FAILURE.plusSeconds(5);
        final var firstOutage = LeaseCallWait.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(firstOutage.next(failureAt, MAX_BACKOFF).retryAt())
                .isEqualTo(failureAt.plusSeconds(2));
    }

    @Test
    void dealerWaitsUntilTheRetryTimeAndNotAtIt() {
        final var leaseCallWait = LeaseCallWait.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(leaseCallWait.waitsAt(FIRST_FAILURE)).isTrue();
        assertThat(leaseCallWait.waitsAt(leaseCallWait.retryAt().minusMillis(1))).isTrue();
        assertThat(leaseCallWait.waitsAt(leaseCallWait.retryAt())).isFalse();
    }
}
