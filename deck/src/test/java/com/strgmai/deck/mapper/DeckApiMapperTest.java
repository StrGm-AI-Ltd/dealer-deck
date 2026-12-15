package com.strgmai.deck.mapper;

import static com.strgmai.deck.api.model.Implementation.EXTERNAL;
import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.WorkerState.LEASED;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.LeaseReduction;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfile.Quantization;
import com.strgmai.deck.model.OfferedProfile.SpeedPoint;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.ServerState.Worker;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** DECK's domain objects as the API's models: every field carried over, and time in the API's milliseconds. */
class DeckApiMapperTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final OfferedProfile LOCAL_PROFILE = new OfferedProfile(
            new ModelProfileId("small-a"),
            new ModelName("stub/small-a"),
            null,
            32768,
            new Quantization("q4_k_m", 4.0),
            LOADED,
            3000,
            List.of(new LeaseReduction(new ModelProfileId("large"), 1)),
            new Prices(0.1, 0.05, 0.3),
            2,
            1,
            List.of(new SpeedPoint(4096, 800, 40))
    );
    private static final OfferedProfile EXTERNAL_PROFILE = new OfferedProfile(
            new ModelProfileId("nebius/large"),
            new ModelName("Qwen3-235B"),
            "nebius",
            131072,
            null,
            LOADED,
            null,
            List.of(),
            new Prices(0.2, 0.05, 0.6),
            null,
            0,
            List.of()
    );
    private static final LeaseSnapshot READY_LEASE = new LeaseSnapshot(
            new LeaseId("lease-1"),
            new ModelProfileId("small-a"),
            READY,
            new SessionRef("agent-a/s-1"),
            Instant.ofEpochMilli(1000),
            Instant.ofEpochMilli(4000),
            new TokenUsage(10, 2, 3, true),
            TokenPrices.NONE
    );

    @Test
    void aProfileKeepsItsQuantizationLimitationsPricesBudgetAndSpeeds() {
        final var modelProfiles = DeckApiMapper.modelProfiles(
                new OfferedProfiles(new ServerName("stub"), STUB, List.of(LOCAL_PROFILE))
        );
        assertThat(modelProfiles.getServer()).isEqualTo(new ServerName("stub"));
        assertThat(modelProfiles.getImplementation()).isEqualTo(STUB);
        final var profile = modelProfiles.getProfiles().getFirst();
        assertThat(profile.getId()).isEqualTo(new ModelProfileId("small-a"));
        assertThat(profile.getQuantization()).isNotNull();
        assertThat(profile.getQuantization().getFormat()).isEqualTo("q4_k_m");
        assertThat(profile.getQuantization().getBitsPerWeight()).isEqualTo(4.0);
        assertThat(profile.getLoadingTimeMs()).isEqualTo(3000);
        assertThat(profile.getLimitations()).isNotNull();
        assertThat(profile.getLimitations().getLeaseReductions()).singleElement()
                .satisfies(reduction -> assertThat(reduction.getProfileId()).isEqualTo(new ModelProfileId("large")));
        assertThat(profile.getPrices()).isNotNull();
        assertThat(profile.getPrices().getOutputPerMTok()).isEqualTo(0.3);
        assertThat(profile.getMaxLeases()).isEqualTo(2);
        assertThat(profile.getActiveLeases()).isEqualTo(1);
        assertThat(profile.getSpeeds())
                .singleElement()
                .satisfies(speed -> assertThat(speed.getDecodeTokensPerSecond()).isEqualTo(40));
    }

    @Test
    void anExternalProfileNamesItsProviderAndHasNoQuantization() {
        final var profile = DeckApiMapper.modelProfiles(
                new OfferedProfiles(new ServerName("nebius"), EXTERNAL, List.of(EXTERNAL_PROFILE))
        )
                .getProfiles()
                .getFirst();
        assertThat(profile.getProvider()).isEqualTo("nebius");
        assertThat(profile.getQuantization()).isNull();
        assertThat(profile.getMaxLeases()).isNull();
    }

    @Test
    void aLeaseHasItsTimesInMillisecondsAndItsUsage() {
        final var lease = DeckApiMapper.lease(READY_LEASE);
        assertThat(lease.getCreatedAtMs()).isEqualTo(1000);
        assertThat(lease.getReadyAtMs()).isEqualTo(4000);
        assertThat(lease.getUsage()).isNotNull();
        assertThat(lease.getUsage().getPromptTokens()).isEqualTo(10);
        assertThat(lease.getUsage().getEstimated()).isTrue();
        final var loading = new LeaseSnapshot(
                new LeaseId("lease-2"),
                new ModelProfileId("small-a"),
                LOADING,
                new SessionRef("agent-a/s-2"),
                Instant.ofEpochMilli(1000),
                null,
                new TokenUsage(0, 0, 0, false),
                TokenPrices.NONE
        );
        assertThat(DeckApiMapper.lease(loading).getReadyAtMs()).isNull();
    }

    @Test
    void theStateCarriesItsProfilesLeasesWorkersAndSpend() {
        final var deckState = DeckApiMapper.deckState(
                new ServerState(
                        new ServerName("stub"),
                        STUB,
                        null,
                        List.of(LOCAL_PROFILE),
                        List.of(READY_LEASE),
                        List.of(new Worker("w1", "small-a", LEASED)),
                        0.25
                )
        );
        assertThat(deckState.getProfiles()).hasSize(1);
        assertThat(deckState.getLeases())
                .singleElement()
                .satisfies(lease -> assertThat(lease.getId()).isEqualTo(new LeaseId("lease-1")));
        assertThat(deckState.getWorkers()).singleElement().satisfies(worker -> {
            assertThat(worker.getId()).isEqualTo("w1");
            assertThat(worker.getLoadedProfile()).isEqualTo("small-a");
            assertThat(worker.getState()).isEqualTo(LEASED);
        });
        assertThat(deckState.getSpendUsd()).isEqualTo(0.25);
        assertThat(deckState.getProvider()).isNull();
    }

    @Test
    void anErrorIsTheDocumentedBodyAsAResponseOrAnEvent() {
        final var errorResponse = DeckApiMapper.errorResponse(
                "Missing header",
                "invalid_request_error",
                "X-Lease-Id"
        );
        assertThat(errorResponse.getError().getMessage()).isEqualTo("Missing header");
        assertThat(errorResponse.getError().getParam()).isEqualTo("X-Lease-Id");
        assertThat(
                DeckApiMapper.errorEvent(
                        JSON,
                        "Provider nebius's stream broke off",
                        "upstream_error"
                )
        )
                .isEqualTo(
                        "data: {\"error\":{\"message\":\"Provider nebius's stream broke off\",\"type\":\"upstream_error\",\"code\":null,\"param\":null}}\n\n"
                );
        final var conflict = DeckApiMapper.leaseConflict(
                "Blocked",
                "lease_conflict",
                List.of(new LeaseId("lease-0"))
        );
        assertThat(conflict.getBlockers()).containsExactly(new LeaseId("lease-0"));
        assertThat(conflict.getError().getType()).isEqualTo("lease_conflict");
    }
}
