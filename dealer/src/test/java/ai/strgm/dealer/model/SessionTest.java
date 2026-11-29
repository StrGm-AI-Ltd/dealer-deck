package ai.strgm.dealer.model;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.NEBIUS;
import static ai.strgm.dealer.DealerFixtures.PRICES;
import static ai.strgm.dealer.DealerFixtures.QWEN;
import static ai.strgm.dealer.DealerFixtures.SMALL_A;
import static ai.strgm.dealer.DealerFixtures.STUB;
import static org.assertj.core.api.Assertions.assertThat;

import ai.strgm.dealer.api.model.ServerType;
import ai.strgm.dealer.api.model.SessionLeaseState;
import ai.strgm.dealer.model.Session.HeldLease;
import ai.strgm.deck.api.model.LeaseState;
import ai.strgm.deck.client.model.DeckLease;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ModelName;
import ai.strgm.types.Priority;
import ai.strgm.types.SessionId;
import ai.strgm.types.SessionRef;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** A session's lease over its life: placed, reused, idle, evicted or switched, and what it reports at each step. */
class SessionTest {
    private static final ModelName SMALL_MODEL = new ModelName("small-a");
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final Duration MIN_LEASE = Duration.ofSeconds(15);
    private static final Duration IDLE = Duration.ofSeconds(10);

    private final Session session = new Session(AGENT_A, new SessionId("s-1"));

    private LeaseRequest leaseRequest(final ModelName modelName) {
        return new LeaseRequest(session, modelName, Priority.DEFAULT_REQUEST, 0);
    }

    private RequestPlacement placeOnReadyLease(final Instant readyAt) {
        return session.placeOnLease(leaseRequest(SMALL_MODEL), SMALL_A, new DeckLease(LEASE_ID, LeaseState.READY, readyAt));
    }

    @Test
    void aNewSessionHoldsNoLeaseAndIsKnownToDeckByItsClientAndId() {
        assertThat(session.ref()).isEqualTo(new SessionRef("agent-a/s-1"));
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.heldLease()).isNull();
        final var snapshot = session.snapshot(Instant.now());
        assertThat(snapshot.leaseState()).isEqualTo(SessionLeaseState.NONE);
        assertThat(snapshot.deckServer()).isNull();
        assertThat(snapshot.leaseId()).isNull();
        assertThat(snapshot.leaseAge()).isNull();
        assertThat(snapshot.requests()).isZero();
    }

    @Test
    void aSessionQueuesOneLeaseRequestAndForgetsOnlyThatOne() {
        final var first = leaseRequest(SMALL_MODEL);
        session.queue(first);
        session.dequeue(leaseRequest(SMALL_MODEL));
        assertThat(session.pendingLeaseRequest()).isSameAs(first);
        session.dequeue(first);
        assertThat(session.pendingLeaseRequest()).isNull();
    }

    @Test
    void aRequestPlacedOnAReadyLeaseIsInFlightAndTheSessionReportsTheLease() {
        session.recordRequest();
        final var readyAt = Instant.now().minusSeconds(5);
        session.queue(leaseRequest(SMALL_MODEL));
        final var requestPlacement = placeOnReadyLease(readyAt);
        assertThat(requestPlacement).isEqualTo(new RequestPlacement(session, SMALL_A, LEASE_ID));
        assertThat(session.pendingLeaseRequest()).isNull();
        assertThat(session.isReady()).isTrue();
        assertThat(session.inFlight()).isEqualTo(1);
        assertThat(session.holds(LEASE_ID, STUB)).isTrue();
        assertThat(session.holds(new LeaseId("lease-2"), STUB)).isFalse();
        assertThat(session.holds(LEASE_ID, NEBIUS)).isFalse();
        final var snapshot = session.snapshot(readyAt.plusSeconds(7));
        assertThat(snapshot.modelName()).isEqualTo(SMALL_MODEL);
        assertThat(snapshot.deckServer()).isEqualTo(STUB.name());
        assertThat(snapshot.serverType()).isEqualTo(ServerType.LOCAL);
        assertThat(snapshot.profileId()).isEqualTo(SMALL_A.profile().id());
        assertThat(snapshot.leaseId()).isEqualTo(LEASE_ID);
        assertThat(snapshot.leaseState()).isEqualTo(SessionLeaseState.READY);
        assertThat(snapshot.leaseAge()).isEqualTo(Duration.ofSeconds(7));
        assertThat(snapshot.idle()).isEqualTo(Duration.ZERO);
        assertThat(snapshot.requests()).isEqualTo(1);
    }

    @Test
    void aLeaseThatIsLoadingBecomesReadyWhenDeckSays() {
        session.placeOnLease(leaseRequest(SMALL_MODEL), SMALL_A, new DeckLease(LEASE_ID, LeaseState.LOADING, null));
        assertThat(session.isReady()).isFalse();
        assertThat(session.snapshot(Instant.now()).leaseState()).isEqualTo(SessionLeaseState.LOADING);
        assertThat(session.snapshot(Instant.now()).leaseAge()).isNull();
        final var before = Instant.now();
        session.markReady(new DeckLease(LEASE_ID, LeaseState.READY, null));
        assertThat(session.isReady()).isTrue();
        assertThat(session.snapshot(before.plusSeconds(3)).leaseAge()).isLessThanOrEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void aSessionReusesItsLeaseOnlyForItsModelAndNotWhileItsEvicted() {
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
        placeOnReadyLease(Instant.now().minusSeconds(60));
        assertThat(session.canReuseLease(SMALL_MODEL)).isTrue();
        assertThat(session.canReuseLease(new ModelName("large"))).isFalse();
        assertThat(session.reuseLease()).isEqualTo(new RequestPlacement(session, SMALL_A, LEASE_ID));
        assertThat(session.inFlight()).isEqualTo(2);
        session.markEvicting(Instant.now(), MIN_LEASE);
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
    }

    @Test
    void anEndedRequestAddsItsUsageAndCostAndNeverCountsBelowZero() {
        final var requestPlacement = session.placeOnLease(leaseRequest(new ModelName("nebius/Qwen3")), QWEN, new DeckLease(LEASE_ID, LeaseState.READY, Instant.now()));
        session.endRequest(1000, 200, 500, requestPlacement.profileRef().profile().prices());
        session.endRequest(10, 0, 5, PRICES);
        assertThat(session.inFlight()).isZero();
        final var snapshot = session.snapshot(Instant.now());
        assertThat(snapshot.promptTokens()).isEqualTo(1010);
        assertThat(snapshot.cachedTokens()).isEqualTo(200);
        assertThat(snapshot.completionTokens()).isEqualTo(505);
        assertThat(snapshot.costUsd()).isEqualTo(PRICES.costUsd(1000, 200, 500) + PRICES.costUsd(10, 0, 5));
    }

    @Test
    void anIdleLeaseIsReleasedOnlyWithNothingInFlightAndNoEvictionPending() {
        placeOnReadyLease(Instant.now().minusSeconds(60));
        final var later = Instant.now().plus(IDLE).plusSeconds(1);
        assertThat(session.clearLeaseIfIdle(later, IDLE)).as("a request in flight").isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.clearLeaseIfIdle(Instant.now(), IDLE)).as("not idle long enough").isNull();
        assertThat(session.snapshot(later).idle()).isGreaterThan(IDLE);
        final var released = session.clearLeaseIfIdle(later, IDLE);
        assertThat(released).isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.snapshot(later).leaseState()).isEqualTo(SessionLeaseState.RELEASED_IDLE);
        assertThat(session.clearLeaseIfIdle(later, IDLE)).as("nothing left to release").isNull();
    }

    @Test
    void aLeaseIsEvictedOnlyAfterTheMinimumLeaseAndOnceItsRequestsEnd() {
        final var readyAt = Instant.now();
        placeOnReadyLease(readyAt);
        assertThat(session.markEvicting(readyAt.plus(MIN_LEASE).minusSeconds(1), MIN_LEASE)).as("within the minimum lease").isFalse();
        assertThat(session.markEvicting(readyAt.plus(MIN_LEASE).plusSeconds(1), MIN_LEASE)).isTrue();
        assertThat(session.markEvicting(readyAt.plus(MIN_LEASE).plusSeconds(2), MIN_LEASE)).as("marked already").isFalse();
        assertThat(session.snapshot(Instant.now()).leaseState()).isEqualTo(SessionLeaseState.EVICTING);
        assertThat(session.evictionDue()).as("a request in flight").isFalse();
        assertThat(session.clearLeaseIfIdle(Instant.now().plus(IDLE).plusSeconds(1), IDLE)).as("an eviction pending").isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.evictionDue()).isTrue();
        assertThat(session.clearLeaseForEviction()).isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        final var snapshot = session.snapshot(Instant.now());
        assertThat(snapshot.leaseState()).isEqualTo(SessionLeaseState.EVICTED);
        assertThat(snapshot.evictPending()).isFalse();
        assertThat(session.evictionDue()).isFalse();
    }

    /** A lease that never became ready has no minimum lease to wait out. */
    @Test
    void aLoadingLeaseCanBeEvictedAtOnce() {
        session.placeOnLease(leaseRequest(SMALL_MODEL), SMALL_A, new DeckLease(LEASE_ID, LeaseState.LOADING, null));
        assertThat(session.markEvicting(Instant.now(), MIN_LEASE)).isTrue();
    }

    /**
     * A lease DECK no longer has is cleared only if the session still holds it (#118): another request may have placed
     * the session on a new lease already. The session then reports it as lost, holding nothing.
     */
    @Test
    void aLostLeaseIsClearedOnlyIfTheSessionStillHoldsIt() {
        placeOnReadyLease(Instant.now());
        assertThat(session.clearLostLease(new LeaseId("lease-0"))).isNull();
        assertThat(session.holdsLease()).isTrue();
        final var lostLease = session.clearLostLease(LEASE_ID);
        assertThat(lostLease).isNotNull().extracting(HeldLease::id).isEqualTo(LEASE_ID);
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
        final var snapshot = session.snapshot(Instant.now());
        assertThat(snapshot.leaseState()).isEqualTo(SessionLeaseState.LOST);
        assertThat(snapshot.leaseId()).isNull();
        assertThat(session.clearLostLease(LEASE_ID)).isNull();
    }

    @Test
    void aModelSwitchReleasesTheLeaseOnceItsRequestsEnd() {
        placeOnReadyLease(Instant.now());
        assertThat(session.clearLeaseForSwitch()).as("a request in flight").isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.clearLeaseForSwitch()).isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        assertThat(session.snapshot(Instant.now()).leaseState()).isEqualTo(SessionLeaseState.RELEASED);
        assertThat(session.clearLeaseForSwitch()).as("nothing left to release").isNull();
        assertThat(session.clearLeaseForEviction()).isNull();
        assertThat(session.snapshot(Instant.now()).leaseState()).isEqualTo(SessionLeaseState.RELEASED);
    }
}
