package com.strgmai.deck.model;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import org.junit.jupiter.api.Test;

/**
 * A lease's state and usage over its life (loading, ready, then released or evicted, never back), and what it costs.
 */
class LeaseRecordTest {
    private static final ModelProfileId PROFILE_ID = new ModelProfileId("small-a");
    private static final SessionRef SESSION_REF = new SessionRef("agent-a/s-1");
    private static final TokenPrices PRICES = new TokenPrices(1.0, 0.5, 2.0);
    private static final ModelProfile PROFILE = new ModelProfile(
            PROFILE_ID,
            new ModelName("stub/small-a"),
            32768,
            null,
            null,
            new ModelName("stub/small-a"),
            PRICES,
            null
    );

    @Test
    void aLeaseGrantedReadyIsReadyAtOnceUnderAShortRandomId() {
        final var leaseRecord = new LeaseRecord(PROFILE, SESSION_REF, READY);
        final var lease = leaseRecord.snapshot();
        assertThat(lease.id().value()).matches("lease-[0-9a-f]{8}");
        assertThat(lease.id()).isNotEqualTo(new LeaseRecord(PROFILE, SESSION_REF, READY).id());
        assertThat(lease.profileId()).isEqualTo(PROFILE_ID);
        assertThat(leaseRecord.profile()).isEqualTo(PROFILE);
        assertThat(lease.sessionRef()).isEqualTo(SESSION_REF);
        assertThat(lease.state()).isEqualTo(READY);
        assertThat(lease.readyAt()).isEqualTo(lease.createdAt());
        assertThat(leaseRecord.active()).isTrue();
    }

    @Test
    void aLoadingLeaseIsActiveAndBecomesReady() {
        final var leaseRecord = new LeaseRecord(PROFILE, SESSION_REF, LOADING);
        assertThat(leaseRecord.active()).isTrue();
        assertThat(leaseRecord.snapshot().readyAt()).isNull();
        leaseRecord.markReady();
        assertThat(leaseRecord.state()).isEqualTo(READY);
        assertThat(leaseRecord.snapshot().readyAt())
                .isNotNull()
                .isAfterOrEqualTo(leaseRecord.snapshot().createdAt());
    }

    @Test
    void anEndedLeaseStaysEnded() {
        final var leaseRecord = new LeaseRecord(PROFILE, SESSION_REF, LOADING);
        leaseRecord.end(EVICTED);
        assertThat(leaseRecord.active()).isFalse();
        leaseRecord.markReady();
        leaseRecord.end(RELEASED);
        assertThat(leaseRecord.state()).isEqualTo(EVICTED);
        assertThat(leaseRecord.snapshot().readyAt()).isNull();
    }

    @Test
    void usageAddsUpAndAnyEstimateMarksItEstimated() {
        final var leaseRecord = new LeaseRecord(PROFILE, SESSION_REF, READY);
        leaseRecord.addUsage(100, 20, 10, false);
        assertThat(leaseRecord.snapshot().usage()).isEqualTo(new TokenUsage(100, 20, 10, false));
        leaseRecord.addUsage(50, 0, 5, true);
        leaseRecord.addUsage(1, 1, 1, false);
        assertThat(leaseRecord.snapshot().usage()).isEqualTo(new TokenUsage(151, 21, 16, true));
    }

    @Test
    void aLeaseCostsItsUsageAtThePricesItWasGrantedWith() {
        final var leaseRecord = new LeaseRecord(PROFILE, SESSION_REF, READY);
        // 800,000 uncached prompt tokens at 1.0, 200,000 cached at 0.5 and 500,000 completion tokens at 2.0 per million
        leaseRecord.addUsage(1_000_000, 200_000, 500_000, false);
        final var lease = leaseRecord.snapshot();
        assertThat(lease.prices()).isEqualTo(PRICES);
        assertThat(lease.costUsd()).isCloseTo(0.8 + 0.1 + 1.0, within(1e-9));
    }
}
