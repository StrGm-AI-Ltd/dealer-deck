package com.strgmai.deck.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The lease store both DECK servers share, through a server that grants every lease, loading. */
class AbstractDeckServerTest {
    private static final ModelProfileId SMALL = new ModelProfileId("small-a");
    private static final ModelProfileId LARGE = new ModelProfileId("large");
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");
    private static final int RECENT_LEASES = 2;
    private static final Map<ModelProfileId, ModelProfile> PROFILES = Map.of(
            SMALL,
            profile(SMALL, new TokenPrices(1.0, 0, 0)),
            LARGE,
            profile(LARGE, new TokenPrices(3.0, 0, 0))
    );

    private final GrantingServer server = new GrantingServer();

    @Test
    void aSessionThatAsksAgainForTheSameProfileGetsTheLeaseItHolds() {
        final var first = server.acquireLease(SMALL, SESSION);
        final var again = server.acquireLease(SMALL, SESSION);
        assertThat(first.created()).isTrue();
        assertThat(again.created()).isFalse();
        assertThat(again.lease().id()).isEqualTo(first.lease().id());
        assertThat(server.acquireLease(LARGE, SESSION).created()).isTrue();
        assertThat(server.acquireLease(SMALL, OTHER_SESSION).created()).isTrue();
    }

    /** Reading a profile may wait for the database, so it happens before the lock that every lease operation needs. */
    @Test
    void theProfileIsReadBeforeTheLockIsTakenAndAnUnknownOneIsRefused() {
        server.acquireLease(SMALL, SESSION);
        assertThat(server.lockHeldWhileReadingProfile).containsExactly(false);
        assertThat(server.grantedLeaseRecords.getFirst().profile()).isEqualTo(PROFILES.get(SMALL));

        assertThatThrownBy(() -> server.acquireLease(new ModelProfileId("unknown"), SESSION))
                .isInstanceOf(UnknownProfileException.class);
        assertThat(server.grantedLeaseRecords).hasSize(1);
    }

    @Test
    void aSessionWhoseLeaseEndedGetsANewOne() {
        final var first = server.acquireLease(SMALL, SESSION);
        server.releaseLease(first.lease().id());
        final var next = server.acquireLease(SMALL, SESSION);
        assertThat(next.created()).isTrue();
        assertThat(next.lease().id()).isNotEqualTo(first.lease().id());
    }

    @Test
    void theActiveLeasesCanBeFilteredByProfileAndSession() {
        final var small = server.acquireLease(SMALL, SESSION).lease();
        final var large = server.acquireLease(LARGE, SESSION).lease();
        final var otherSmall = server.acquireLease(SMALL, OTHER_SESSION).lease();
        server.releaseLease(large.id());
        assertThat(ids(server.leases(null, null))).containsExactly(small.id(), otherSmall.id());
        assertThat(ids(server.leases(SMALL, null))).containsExactly(small.id(), otherSmall.id());
        assertThat(ids(server.leases(null, OTHER_SESSION))).containsExactly(otherSmall.id());
        assertThat(ids(server.leases(SMALL, SESSION))).containsExactly(small.id());
        assertThat(server.leases(LARGE, null)).isEmpty();
        assertThat(server.activeLeaseIds(SMALL)).containsExactly(small.id(), otherSmall.id());
        assertThat(server.activeLeaseRecords())
                .extracting(LeaseRecord::id)
                .containsExactly(small.id(), otherSmall.id());
    }

    @Test
    void aLeaseIsReleasedOrEvictedOnceAndStaysSo() {
        final var released = server.acquireLease(SMALL, SESSION).lease();
        final var evicted = server.acquireLease(LARGE, SESSION).lease();
        server.releaseLease(released.id());
        assertThat(server.evictLease(evicted.id()).state()).isEqualTo(EVICTED);
        assertThat(server.evictLease(released.id()).state()).isEqualTo(RELEASED);
        assertThat(server.lease(released.id()).state()).isEqualTo(RELEASED);
    }

    @Test
    void anUnknownLeaseIsRefused() {
        final var unknown = new LeaseId("lease-none");
        assertThatThrownBy(() -> server.lease(unknown))
                .isInstanceOf(UnknownLeaseException.class)
                .hasMessage("Unknown lease: lease-none");
        assertThatThrownBy(() -> server.releaseLease(unknown))
                .isInstanceOf(UnknownLeaseException.class);
        assertThatThrownBy(() -> server.evictLease(unknown))
                .isInstanceOf(UnknownLeaseException.class);
        assertThatThrownBy(() -> server.activeLeaseRecord(unknown))
                .isInstanceOf(UnknownLeaseException.class);
    }

    @Test
    void aChatOnlyGetsAnActiveLease() {
        final var lease = server.acquireLease(SMALL, SESSION).lease();
        assertThat(server.activeLeaseRecord(lease.id()).id()).isEqualTo(lease.id());
        server.evictLease(lease.id());
        assertThatThrownBy(() -> server.activeLeaseRecord(lease.id()))
                .isInstanceOf(LeaseInactiveException.class)
                .hasMessage("Lease " + lease.id() + " is evicted");
    }

    @Test
    void aLoadingLeaseBecomesReadyAndCollectsUsage() {
        final var leaseRecord = server.activeLeaseRecord(
                server.acquireLease(SMALL, SESSION).lease().id()
        );
        assertThat(server.isLoading(leaseRecord)).isTrue();
        server.markReady(leaseRecord);
        assertThat(server.isLoading(leaseRecord)).isFalse();
        server.addUsage(leaseRecord, 10, 2, 3, true);
        assertThat(server.lease(leaseRecord.id()).usage())
                .isEqualTo(new LeaseSnapshot.TokenUsage(10, 2, 3, true));
    }

    @Test
    void theStateReportsOnlyTheMostRecentLeases() {
        final var oldest = server.acquireLease(SMALL, SESSION).lease();
        final var middle = server.acquireLease(LARGE, SESSION).lease();
        final var newest = server.acquireLease(SMALL, OTHER_SESSION).lease();
        assertThat(ids(server.allLeases())).containsExactly(oldest.id(), middle.id(), newest.id());
        assertThat(ids(server.recentLeases())).containsExactly(middle.id(), newest.id());
    }

    @Test
    void fewerLeasesThanTheLimitAreAllRecent() {
        final var only = server.acquireLease(SMALL, SESSION).lease();
        assertThat(ids(server.recentLeases())).containsExactly(only.id());
    }

    @Test
    void theSpendIsEveryLeasesUsageAtItsOwnPrices() {
        server.acquireLease(SMALL, SESSION);
        server.acquireLease(LARGE, SESSION);
        server.acquireLease(SMALL, OTHER_SESSION);
        server.grantedLeaseRecords.forEach(
                leaseRecord -> server.addUsage(leaseRecord, 1_000_000, 0, 0, false)
        );
        assertThat(server.spendUsd()).isCloseTo(1.0 + 3.0 + 1.0, within(1e-9));
    }

    private static ModelProfile profile(final ModelProfileId profileId, final TokenPrices prices) {
        return new ModelProfile(
                profileId,
                new ModelName(profileId.value()),
                32768,
                null,
                null,
                new ModelName(profileId.value()),
                prices,
                null
        );
    }

    private static List<LeaseId> ids(final List<LeaseSnapshot> leases) {
        return leases.stream()
                .map(LeaseSnapshot::id)
                .toList();
    }

    /** A server with unbounded capacity, whose leases start loading. */
    private static final class GrantingServer extends AbstractDeckServer {
        final List<LeaseRecord> grantedLeaseRecords = new ArrayList<>();

        GrantingServer() {
            super(
                    new DeckProperties(new ServerName("test"), "deck-key", RECENT_LEASES),
                    JsonMapper.builder().build()
            );
        }

        /** Whether the lock was held while a profile was read, once one has been. */
        final List<Boolean> lockHeldWhileReadingProfile = new ArrayList<>();

        @Override
        protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
            lockHeldWhileReadingProfile.add(Thread.holdsLock(lock));
            final var profile = PROFILES.get(profileId);
            if (profile == null) {
                throw new UnknownProfileException(profileId);
            }
            return profile;
        }

        @Override
        protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
            final var leaseRecord = registerLease(profile, sessionRef, LOADING);
            grantedLeaseRecords.add(leaseRecord);
            return leaseRecord;
        }

        @Override
        public OfferedProfiles modelProfiles() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerState state() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatStream openChatStream(
                final LeaseId leaseId,
                final @Nullable String providerAuthorization,
                final ChatRequest chatRequest
        ) {
            throw new UnsupportedOperationException();
        }
    }
}
