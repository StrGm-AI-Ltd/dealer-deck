package com.strgmai.dealer.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** How long DEALER waits before its next lease call to a server that it couldn't reach (#463). */
class LeaseOutageTest {
    private static final Instant FIRST_FAILURE = Instant.parse("2026-12-25T10:00:00Z");
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    @Test
    void theFirstFailureWaitsTheFirstBackoff() {
        final var leaseOutage = LeaseOutage.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(leaseOutage.backoff()).isEqualTo(FIRST_BACKOFF);
        assertThat(leaseOutage.retryAt()).isEqualTo(FIRST_FAILURE.plus(FIRST_BACKOFF));
    }

    /** Each further failure doubles the wait, counted from that failure, until the wait reaches the maximum. */
    @Test
    void eachFurtherFailureDoublesTheWaitUpToTheMaximum() {
        final var expectedBackoffSeconds = List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L);
        final var backoffSeconds = Stream.iterate(
                        LeaseOutage.first(FIRST_FAILURE, FIRST_BACKOFF),
                        leaseOutage -> leaseOutage.next(leaseOutage.retryAt(), MAX_BACKOFF)
                )
                .limit(expectedBackoffSeconds.size())
                .map(LeaseOutage::backoff)
                .map(Duration::toSeconds)
                .toList();
        assertThat(backoffSeconds).isEqualTo(expectedBackoffSeconds);
        final var failureAt = FIRST_FAILURE.plusSeconds(5);
        final var firstOutage = LeaseOutage.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(firstOutage.next(failureAt, MAX_BACKOFF).retryAt())
                .isEqualTo(failureAt.plusSeconds(2));
    }

    @Test
    void dealerWaitsUntilTheRetryTimeAndNotAtIt() {
        final var leaseOutage = LeaseOutage.first(FIRST_FAILURE, FIRST_BACKOFF);
        assertThat(leaseOutage.waitsAt(FIRST_FAILURE)).isTrue();
        assertThat(leaseOutage.waitsAt(leaseOutage.retryAt().minusMillis(1))).isTrue();
        assertThat(leaseOutage.waitsAt(leaseOutage.retryAt())).isFalse();
    }
}
