package com.strgmai.deck.model;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static java.lang.Thread.State.BLOCKED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A server's leases: the only place one changes, under the server's lock, which the store takes itself. */
class LeaseStoreTest {
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(10);
    private static final ModelProfile SMALL = profile("small-a");
    private static final ModelProfile LARGE = profile("large");
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");

    /** The server's lock, which the store takes itself. */
    private final Object lock = new Object();
    private final LeaseStore leaseStore = new LeaseStore(lock);

    /** No caller can skip the server's lock, or take another: the store takes the lock itself, so a call waits for it. */
    @Test
    void aCallWaitsForTheServersLock() throws InterruptedException {
        final var leaseRecord = leaseStore.register(SMALL, SESSION, LOADING);
        final var readying = new Thread(() -> leaseStore.markReady(leaseRecord));
        synchronized (lock) {
            readying.start();
            await().atMost(WAIT_LIMIT).until(() -> readying.getState() == BLOCKED);
        }
        readying.join(WAIT_LIMIT.toMillis());

        assertThat(readying.isAlive()).isFalse();
        assertThat(leaseStore.isLoading(leaseRecord)).isFalse();
    }

    @Test
    void aSessionsActiveLeaseOnAProfileIsFoundUntilItEnds() {
        final var leaseRecord = leaseStore.register(SMALL, SESSION, READY);

        assertThat(leaseStore.activeLeaseOf(SMALL.id(), SESSION)).containsSame(leaseRecord);
        assertThat(leaseStore.activeLeaseOf(LARGE.id(), SESSION)).isEmpty();
        assertThat(leaseStore.activeLeaseOf(SMALL.id(), OTHER_SESSION)).isEmpty();

        leaseStore.end(leaseRecord, EVICTED);

        assertThat(leaseStore.activeLeaseOf(SMALL.id(), SESSION)).isEmpty();
    }

    @Test
    void aChatOnlyGetsAnActiveLease() {
        final var leaseRecord = leaseStore.register(SMALL, SESSION, READY);
        assertThat(leaseStore.activeLease(leaseRecord.id())).isSameAs(leaseRecord);

        leaseStore.evict(leaseRecord.id());

        assertThatThrownBy(() -> leaseStore.activeLease(leaseRecord.id()))
                .isInstanceOf(LeaseInactiveException.class)
                .hasMessage("Lease " + leaseRecord.id() + " is evicted");
        assertThatThrownBy(() -> leaseStore.activeLease(new LeaseId("lease-none")))
                .isInstanceOf(UnknownLeaseException.class);
    }

    @Test
    void theActiveLeasesAreListedOldestFirstAndEveryLeaseIsSnapshotted() {
        final var small = leaseStore.register(SMALL, SESSION, READY);
        final var large = leaseStore.register(LARGE, SESSION, READY);
        final var otherSmall = leaseStore.register(SMALL, OTHER_SESSION, LOADING);
        leaseStore.release(large.id());

        assertThat(leaseStore.activeLeases()).containsExactly(small, otherSmall);
        assertThat(leaseStore.activeLeaseIds(SMALL.id())).containsExactly(small.id(), otherSmall.id());
        assertThat(leaseStore.activeLeaseIds(LARGE.id())).isEmpty();
        assertThat(leaseStore.snapshots())
                .extracting(LeaseSnapshot::state)
                .containsExactly(READY, RELEASED, LOADING);
    }

    @Test
    void aLoadingLeaseBecomesReadyAndCollectsUsage() {
        final var leaseRecord = leaseStore.register(SMALL, SESSION, LOADING);
        assertThat(leaseStore.isLoading(leaseRecord)).isTrue();

        leaseStore.markReady(leaseRecord);
        leaseStore.addUsage(leaseRecord, 10, 2, 3, true);

        assertThat(leaseStore.isLoading(leaseRecord)).isFalse();
        assertThat(leaseStore.snapshot(leaseRecord).usage()).isEqualTo(new TokenUsage(10, 2, 3, true));
    }

    @Test
    void anEndedLeaseStaysAsItEnded() {
        final var leaseRecord = leaseStore.register(SMALL, SESSION, READY);
        leaseStore.release(leaseRecord.id());

        leaseStore.end(leaseRecord, EVICTED);

        assertThat(leaseStore.evict(leaseRecord.id()).state()).isEqualTo(RELEASED);
        assertThat(leaseStore.snapshot(leaseRecord.id()).state()).isEqualTo(RELEASED);
    }

    private static ModelProfile profile(final String id) {
        return new ModelProfile(
                new ModelProfileId(id),
                new ModelName(id),
                32768,
                null,
                null,
                new ModelName(id),
                new TokenPrices(1.0, 0.5, 2.0),
                null
        );
    }
}
