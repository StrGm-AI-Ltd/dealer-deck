package com.strgmai.dealer.model;

import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static com.strgmai.dealer.DealerFixtures.NEBIUS;
import static com.strgmai.dealer.DealerFixtures.PRICES;
import static com.strgmai.dealer.DealerFixtures.QWEN;
import static com.strgmai.dealer.DealerFixtures.SMALL_A;
import static com.strgmai.dealer.DealerFixtures.STUB;
import static com.strgmai.dealer.DealerFixtures.VIP;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTED;
import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTING;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOADING;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOST;
import static com.strgmai.dealer.api.model.SessionLeaseState.NONE;
import static com.strgmai.dealer.api.model.SessionLeaseState.READY;
import static com.strgmai.dealer.api.model.SessionLeaseState.RELEASED;
import static com.strgmai.dealer.api.model.SessionLeaseState.RELEASED_IDLE;
import static java.time.Instant.now;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.dealer.model.Session.HeldLease;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import com.strgmai.types.SessionRef;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A session's lease over its life: placed, reused, idle, evicted or switched, and what it reports at each step. */
class SessionTest {
    private static final ModelName SMALL_MODEL = new ModelName("small-a");
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final Duration MIN_LEASE = Duration.ofSeconds(15);
    private static final Duration IDLE = Duration.ofSeconds(10);

    private static final RequestArrival ARRIVAL = new RequestArrival(0, Instant.EPOCH);

    private final Session session = new Session(AGENT_A, new SessionId("s-1"));
    /** The higher-priority lease request that the session's lease is marked for. */
    private final LeaseRequest vipLeaseRequest = new LeaseRequest(
            new Session(VIP, new SessionId("v-1")),
            SMALL_MODEL,
            Priority.DEFAULT_REQUEST,
            new RequestArrival(1, Instant.EPOCH)
    );
    private final Eviction eviction = new Eviction(
            now(),
            AGENT_A.name(),
            new SessionId("s-1"),
            STUB.name(),
            SMALL_A.profile().id(),
            VIP.name(),
            "priority 80 > 50 needs small-a"
    );

    private LeaseRequest leaseRequest(final ModelName modelName) {
        return new LeaseRequest(session, modelName, Priority.DEFAULT_REQUEST, ARRIVAL);
    }

    /** Marks the session's lease for eviction at {@code now}, for {@link #vipLeaseRequest}. */
    private boolean markEvicting(final Instant now) {
        return session.markEvicting(now, MIN_LEASE, vipLeaseRequest, eviction);
    }

    private RequestPlacement placeOnReadyLease(final Instant readyAt) {
        return session.placeOnLease(
                leaseRequest(SMALL_MODEL),
                SMALL_A,
                new DeckLease(LEASE_ID, LeaseState.READY, readyAt)
        );
    }

    /** The session idle time of the domain model: 24 hours. */
    private static final Duration SESSION_IDLE = Duration.ofHours(24);

    /** At {@code now}, a moment one second past the session idle time since the session's last activity. */
    private static Instant pastSessionIdle() {
        return now().plus(SESSION_IDLE).plusSeconds(1);
    }

    /** An idle session with nothing running can end once the session idle time has passed, and not before (#99). */
    @Test
    void anIdleSessionCanEndOnlyAfterTheSessionIdleTime() {
        final var belowSessionIdle = now().plus(SESSION_IDLE).minusSeconds(60);
        assertThat(session.canEnd(belowSessionIdle, SESSION_IDLE)).isFalse();
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isTrue();
    }

    /**
     * A request being placed keeps its session, however long it waits. It may wait outside the scheduler's lock, behind
     * another request's lease request that is then cancelled (#606).
     */
    @Test
    void aRequestBeingPlacedKeepsItsSession() {
        session.addRequestBeingPlaced();
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isFalse();
        session.removeRequestBeingPlaced();
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isTrue();
        assertThatThrownBy(session::removeRequestBeingPlaced)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Session agent-a/s-1 has no request being placed");
    }

    @Test
    void aQueuedLeaseRequestKeepsItsSession() {
        final var queuedLeaseRequest = leaseRequest(SMALL_MODEL);
        session.queueLeaseRequest(queuedLeaseRequest);
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isFalse();
        session.forgetQueuedLeaseRequest(queuedLeaseRequest);
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isTrue();
    }

    /** A request in flight keeps its session, and so does the lease after the request ends, until it's released. */
    @Test
    void aRequestInFlightOrAHeldLeaseKeepsItsSession() {
        placeOnReadyLease(now());
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isFalse();
        session.endRequest(0, 0, 0, SMALL_A.profile().prices());
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isFalse();
        session.clearLeaseIfIdle(pastSessionIdle(), IDLE);
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isTrue();
    }

    /** A request still in flight keeps its session after DECK loses the lease under it (#118). */
    @Test
    void aRequestInFlightKeepsItsSessionAfterItsLeaseIsLost() {
        placeOnReadyLease(now());
        session.clearLostLease(LEASE_ID);
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.canEnd(pastSessionIdle(), SESSION_IDLE)).isFalse();
    }

    /**
     * A session whose id DEALER made is inside only, and so is any session whose id has DEALER's prefix. So the mark
     * comes back with the id, after the session has ended or DEALER has restarted (D384, D435).
     */
    @Test
    void aSessionWithAnIdThatDealerMadeIsInsideOnly() {
        final var dealersSessionId = Session.newDealerSessionId(now());
        assertThat(dealersSessionId.value()).startsWith("dealer-");
        final var uuid = UUID.fromString(dealersSessionId.value().substring("dealer-".length()));
        assertThat(uuid.version()).isEqualTo(7);
        assertThat(new Session(AGENT_A, dealersSessionId).insideOnly()).isTrue();
        final var clientsIdWithThePrefix = new SessionId("dealer-the-clients-own");
        assertThat(new Session(AGENT_A, clientsIdWithThePrefix).insideOnly()).isTrue();
        assertThat(session.insideOnly()).isFalse();
    }

    @Test
    void aNewSessionHoldsNoLeaseAndIsKnownToDeckByItsClientAndId() {
        assertThat(session.ref()).isEqualTo(new SessionRef("agent-a/s-1"));
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.heldLease()).isNull();
        final var snapshot = session.snapshot(now());
        assertThat(snapshot.leaseState()).isEqualTo(NONE);
        assertThat(snapshot.deckServer()).isNull();
        assertThat(snapshot.leaseId()).isNull();
        assertThat(snapshot.leaseAge()).isNull();
        assertThat(snapshot.requests()).isZero();
    }

    @Test
    void aSessionQueuesOneLeaseRequestAndForgetsOnlyThatOne() {
        final var first = leaseRequest(SMALL_MODEL);
        session.queueLeaseRequest(first);
        session.forgetQueuedLeaseRequest(leaseRequest(SMALL_MODEL));
        assertThat(session.queuedLeaseRequest()).isSameAs(first);
        session.forgetQueuedLeaseRequest(first);
        assertThat(session.queuedLeaseRequest()).isNull();
    }

    @Test
    void aRequestPlacedOnAReadyLeaseIsInFlightAndTheSessionReportsTheLease() {
        session.recordRequest();
        final var readyAt = now().minusSeconds(5);
        session.queueLeaseRequest(leaseRequest(SMALL_MODEL));
        final var requestPlacement = placeOnReadyLease(readyAt);
        assertThat(requestPlacement)
                .isEqualTo(new RequestPlacement(session, SMALL_A, LEASE_ID, ARRIVAL));
        assertThat(session.queuedLeaseRequest()).isNull();
        assertThat(session.isReady()).isTrue();
        assertThat(session.inFlight()).isEqualTo(1);
        assertThat(session.holds(LEASE_ID, STUB)).isTrue();
        assertThat(session.holds(new LeaseId("lease-2"), STUB)).isFalse();
        assertThat(session.holds(LEASE_ID, NEBIUS)).isFalse();
        final var snapshot = session.snapshot(readyAt.plusSeconds(7));
        assertThat(snapshot.modelName()).isEqualTo(SMALL_MODEL);
        assertThat(snapshot.deckServer()).isEqualTo(STUB.name());
        assertThat(snapshot.serverType()).isEqualTo(LOCAL);
        assertThat(snapshot.profileId()).isEqualTo(SMALL_A.profile().id());
        assertThat(snapshot.leaseId()).isEqualTo(LEASE_ID);
        assertThat(snapshot.leaseState()).isEqualTo(READY);
        assertThat(snapshot.leaseAge()).isEqualTo(Duration.ofSeconds(7));
        assertThat(snapshot.idle()).isEqualTo(Duration.ZERO);
        assertThat(snapshot.requests()).isEqualTo(1);
    }

    @Test
    void aLeaseThatIsLoadingBecomesReadyWhenDeckSays() {
        session.placeOnLease(
                leaseRequest(SMALL_MODEL),
                SMALL_A,
                new DeckLease(LEASE_ID, LeaseState.LOADING, null)
        );
        assertThat(session.isReady()).isFalse();
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(LOADING);
        assertThat(session.snapshot(now()).leaseAge()).isNull();
        final var before = now();
        session.markReady(new DeckLease(LEASE_ID, LeaseState.READY, null));
        assertThat(session.isReady()).isTrue();
        assertThat(session.snapshot(before.plusSeconds(3)).leaseAge())
                .isLessThanOrEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void aSessionReusesItsLeaseOnlyForItsModelAndNotWhileItsEvicted() {
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
        placeOnReadyLease(now().minusSeconds(60));
        assertThat(session.canReuseLease(SMALL_MODEL)).isTrue();
        assertThat(session.canReuseLease(new ModelName("large"))).isFalse();
        assertThat(session.reuseLease(ARRIVAL))
                .isEqualTo(new RequestPlacement(session, SMALL_A, LEASE_ID, ARRIVAL));
        assertThat(session.inFlight()).isEqualTo(2);
        markEvicting(now());
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
    }

    @Test
    void anEndedRequestAddsItsUsageAndCostAndNeverCountsBelowZero() {
        final var requestPlacement = session.placeOnLease(
                leaseRequest(new ModelName("nebius/Qwen3")),
                QWEN,
                new DeckLease(LEASE_ID, LeaseState.READY, now())
        );
        session.endRequest(1000, 200, 500, requestPlacement.profileRef().profile().prices());
        session.endRequest(10, 0, 5, PRICES);
        assertThat(session.inFlight()).isZero();
        final var snapshot = session.snapshot(now());
        assertThat(snapshot.promptTokens()).isEqualTo(1010);
        assertThat(snapshot.cachedTokens()).isEqualTo(200);
        assertThat(snapshot.completionTokens()).isEqualTo(505);
        assertThat(snapshot.costUsd())
                .isEqualTo(PRICES.costUsd(1000, 200, 500) + PRICES.costUsd(10, 0, 5));
    }

    @Test
    void anIdleLeaseIsReleasedOnlyWithNothingInFlightAndNoEvictionPending() {
        placeOnReadyLease(now().minusSeconds(60));
        final var later = now().plus(IDLE).plusSeconds(1);
        assertThat(session.clearLeaseIfIdle(later, IDLE)).as("a request in flight").isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.clearLeaseIfIdle(now(), IDLE)).as("not idle long enough").isNull();
        assertThat(session.snapshot(later).idle()).isGreaterThan(IDLE);
        final var released = session.clearLeaseIfIdle(later, IDLE);
        assertThat(released).isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.snapshot(later).leaseState()).isEqualTo(RELEASED_IDLE);
        assertThat(session.clearLeaseIfIdle(later, IDLE)).as("nothing left to release").isNull();
    }

    @Test
    void aLeaseIsEvictedOnlyAfterTheMinimumLeaseAndOnceItsRequestsEnd() {
        final var readyAt = now();
        placeOnReadyLease(readyAt);
        assertThat(markEvicting(readyAt.plus(MIN_LEASE).minusSeconds(1)))
                .as("within the minimum lease")
                .isFalse();
        assertThat(markEvicting(readyAt.plus(MIN_LEASE).plusSeconds(1)))
                .isTrue();
        assertThat(markEvicting(readyAt.plus(MIN_LEASE).plusSeconds(2)))
                .as("marked already")
                .isFalse();
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(EVICTING);
        assertThat(session.evictionDue()).as("a request in flight").isFalse();
        assertThat(session.clearLeaseIfIdle(now().plus(IDLE).plusSeconds(1), IDLE))
                .as("an eviction pending")
                .isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.evictionDue()).isTrue();
        assertThat(session.clearLeaseForEviction())
                .isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        final var snapshot = session.snapshot(now());
        assertThat(snapshot.leaseState()).isEqualTo(EVICTED);
        assertThat(snapshot.evictPending()).isFalse();
        assertThat(session.evictionDue()).isFalse();
        assertThat(session.isMarkedFor(vipLeaseRequest))
                .as("the mark ends with the lease")
                .isFalse();
    }

    /** A lease that never became ready has no minimum lease to wait out. */
    @Test
    void aLoadingLeaseCanBeEvictedAtOnce() {
        session.placeOnLease(
                leaseRequest(SMALL_MODEL),
                SMALL_A,
                new DeckLease(LEASE_ID, LeaseState.LOADING, null)
        );
        assertThat(markEvicting(now())).isTrue();
    }

    /**
     * A mark that its lease request no longer needs is undone (#572). The lease state goes back to what the mark
     * replaced, and the lease can be reused, and released when idle, again.
     */
    @Test
    void anUnmarkedLeaseGoesBackToItsStateAndCanBeReusedAgain() {
        placeOnReadyLease(now().minusSeconds(60));
        markEvicting(now());
        session.endRequest(0, 0, 0, PRICES);
        final var later = now().plus(IDLE).plusSeconds(1);
        assertThat(session.clearLeaseIfIdle(later, IDLE)).as("an eviction pending").isNull();
        assertThat(session.isMarkedFor(vipLeaseRequest)).isTrue();
        assertThat(session.isMarkedFor(leaseRequest(SMALL_MODEL))).isFalse();
        assertThat(session.unmarkEvicting()).isSameAs(eviction);
        assertThat(session.isMarkedFor(vipLeaseRequest)).isFalse();
        final var snapshot = session.snapshot(now());
        assertThat(snapshot.leaseState()).isEqualTo(READY);
        assertThat(snapshot.evictPending()).isFalse();
        assertThat(session.canReuseLease(SMALL_MODEL)).isTrue();
        assertThat(session.evictionDue()).isFalse();
        assertThat(session.clearLeaseIfIdle(later, IDLE))
                .isEqualTo(new HeldLease(SMALL_A, LEASE_ID));
    }

    /** An unmarked lease that was loading goes back to loading, unless DECK reported it ready meanwhile. */
    @Test
    void anUnmarkedLeaseKeepsTheReadyStateThatDeckReportedMeanwhile() {
        session.placeOnLease(
                leaseRequest(SMALL_MODEL),
                SMALL_A,
                new DeckLease(LEASE_ID, LeaseState.LOADING, null)
        );
        markEvicting(now());
        session.unmarkEvicting();
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(LOADING);
        markEvicting(now());
        session.markReady(new DeckLease(LEASE_ID, LeaseState.READY, null));
        session.unmarkEvicting();
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(READY);
    }

    @Test
    void aLeaseThatIsntMarkedCantBeUnmarked() {
        placeOnReadyLease(now());
        assertThatThrownBy(session::unmarkEvicting)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-a/s-1's lease isn't marked for eviction");
    }

    /**
     * A lease that DECK no longer has is cleared only if the session still holds it (#118). The check is needed because
     * another request may have placed the session on a new lease already. Once the lost lease is cleared, the session
     * reports it as lost and holds no lease.
     */
    @Test
    void aLostLeaseIsClearedOnlyIfTheSessionStillHoldsIt() {
        placeOnReadyLease(now());
        assertThat(session.clearLostLease(new LeaseId("lease-0"))).isNull();
        assertThat(session.holdsLease()).isTrue();
        final var lostLease = session.clearLostLease(LEASE_ID);
        assertThat(lostLease).isNotNull().extracting(HeldLease::id).isEqualTo(LEASE_ID);
        assertThat(session.holdsLease()).isFalse();
        assertThat(session.canReuseLease(SMALL_MODEL)).isFalse();
        final var snapshot = session.snapshot(now());
        assertThat(snapshot.leaseState()).isEqualTo(LOST);
        assertThat(snapshot.leaseId()).isNull();
        assertThat(session.clearLostLease(LEASE_ID)).isNull();
    }

    @Test
    void aModelSwitchReleasesTheLeaseOnceItsRequestsEnd() {
        placeOnReadyLease(now());
        assertThat(session.clearLeaseForSwitch()).as("a request in flight").isNull();
        session.endRequest(0, 0, 0, PRICES);
        assertThat(session.clearLeaseForSwitch())
                .isEqualTo(new Session.HeldLease(SMALL_A, LEASE_ID));
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(RELEASED);
        assertThat(session.clearLeaseForSwitch()).as("nothing left to release").isNull();
        assertThat(session.clearLeaseForEviction()).isNull();
        assertThat(session.snapshot(now()).leaseState()).isEqualTo(RELEASED);
    }
}
