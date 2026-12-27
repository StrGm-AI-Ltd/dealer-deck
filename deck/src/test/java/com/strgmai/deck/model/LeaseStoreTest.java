package com.strgmai.deck.model;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static com.strgmai.deck.LockAssertions.assertWaitsForTheServersLock;
import static java.util.Map.entry;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A server's leases. The store is the only place where a lease changes, under the server's lock. The store takes that
 * lock itself.
 */
@Tag("concurrency")
class LeaseStoreTest {
    private static final ModelProfile SMALL = profile("small-a");
    private static final ModelProfile LARGE = profile("large");
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");

    /** The server's lock, which the store takes itself. */
    private final Object lock = new Object();
    private final LeaseStore leaseStore = new LeaseStore(lock);

    /**
     * No caller can skip the server's lock, or take another lock. Each public method takes the lock itself, so a call
     * waits for it. If a public method is missing from the list, the test fails. So a new public method is checked too.
     */
    @Test
    void everyPublicMethodWaitsForTheServersLock() throws InterruptedException {
        final var loading = leaseStore.register(SMALL, SESSION, LOADING);
        final var failing = leaseStore.register(LARGE, SESSION, READY);
        final var evicted = leaseStore.register(SMALL, OTHER_SESSION, READY);
        // in an order where each call's arguments are still valid
        final List<Map.Entry<String, Runnable>> calls = List.of(
                entry("acquire", () -> leaseStore.acquire(SMALL, SESSION, (profile, sessionRef) -> loading)),
                entry("register", () -> leaseStore.register(LARGE, OTHER_SESSION, READY)),
                entry("activeLease", () -> leaseStore.activeLease(loading.id())),
                entry("activeLeases", leaseStore::activeLeases),
                entry("activeLeaseIds", () -> leaseStore.activeLeaseIds(SMALL.id())),
                entry("isLoading", () -> leaseStore.isLoading(loading)),
                entry("markReady", () -> leaseStore.markReady(loading)),
                entry("addUsage", () -> leaseStore.addUsage(loading, 10, 2, 3, false)),
                entry("snapshot(LeaseRecord)", () -> leaseStore.snapshot(loading)),
                entry("snapshot(LeaseId)", () -> leaseStore.snapshot(loading.id())),
                entry("snapshots", leaseStore::snapshots),
                entry("activeSnapshots", () -> leaseStore.activeSnapshots(null, null)),
                entry("fail", () -> leaseStore.fail(failing)),
                entry("evict(LeaseRecord)", () -> leaseStore.evict(evicted)),
                entry("release", () -> leaseStore.release(loading.id())),
                entry("evict(LeaseId)", () -> leaseStore.evict(loading.id()))
        );
        final var publicMethods = Arrays.stream(LeaseStore.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .map(Method::getName)
                .collect(toSet());

        assertThat(calls)
                .extracting(call -> call.getKey().replaceFirst("\\(.*", ""))
                .containsAll(publicMethods)
                .allMatch(publicMethods::contains);
        for (final var call : calls) {
            assertWaitsForTheServersLock(lock, call.getKey(), call.getValue());
        }
    }

    /**
     * A session that asks again for a profile gets the live lease that it holds. The grant runs only for a new lease
     * (#65).
     */
    @Test
    void anAcquisitionGrantsUnderTheLockOnlyWhenTheSessionHoldsNoLiveLease() {
        final List<Boolean> grantsUnderTheLock = new ArrayList<>();
        final BiFunction<ModelProfile, SessionRef, LeaseRecord> grant = (profile, sessionRef) -> {
            grantsUnderTheLock.add(Thread.holdsLock(lock));
            return leaseStore.register(profile, sessionRef, READY);
        };

        final var first = leaseStore.acquire(SMALL, SESSION, grant);
        final var again = leaseStore.acquire(SMALL, SESSION, grant);
        final var otherSession = leaseStore.acquire(SMALL, OTHER_SESSION, grant);
        leaseStore.release(first.lease().id());
        final var afterRelease = leaseStore.acquire(SMALL, SESSION, grant);

        assertThat(first.created()).isTrue();
        assertThat(again.created()).isFalse();
        assertThat(again.lease().id()).isEqualTo(first.lease().id());
        assertThat(otherSession.created()).isTrue();
        assertThat(afterRelease.lease().id()).isNotEqualTo(first.lease().id());
        assertThat(grantsUnderTheLock).containsExactly(true, true, true);
    }

    /**
     * The domain model's rule: a session has at most one live lease on a profile. The store keeps the rule, whoever
     * registers the lease.
     */
    @Test
    void aSecondLiveLeaseOfASessionOnAProfileIsRefused() {
        leaseStore.register(SMALL, SESSION, LOADING);
        leaseStore.register(LARGE, SESSION, LOADING);

        assertThatThrownBy(() -> leaseStore.register(SMALL, SESSION, READY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Session agent-a/s-1 already holds a live lease on small-a");
    }

    /**
     * Until DECK's API has a failed state (#175), a lease that fails with its instance ends as evicted. The lease then
     * stays as it ended.
     */
    @Test
    void aLeaseThatFailsEndsEvicted() {
        final var failed = leaseStore.register(SMALL, SESSION, LOADING);
        final var released = leaseStore.register(LARGE, SESSION, READY);
        leaseStore.release(released.id());

        leaseStore.fail(failed);
        leaseStore.fail(released);

        assertThat(leaseStore.snapshot(failed).state()).isEqualTo(EVICTED);
        assertThat(leaseStore.snapshot(released).state()).isEqualTo(RELEASED);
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

        leaseStore.evict(leaseRecord);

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
