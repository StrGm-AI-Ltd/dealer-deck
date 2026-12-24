package com.strgmai.deck.openai.service;

import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.model.ServerType.EXTERNAL;
import static com.strgmai.deck.model.ServerType.LOCAL;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Optional.empty;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.strgmai.deck.api.model.Implementation;
import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.ProviderCredentialMissingException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.openai.client.ProviderClient;
import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.openai.client.OpenAiChatStream;
import com.strgmai.openai.client.OpenAiChatStreams;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The DECK server backed by an OpenAI-compatible provider: its profiles, its lease budgets, its spend and its streams.
 */
class OpenAiCompatibleServerTest {
    /** DEALER's key for the DECK server, as an {@link ApiKey}. */
    private static final ApiKey DECK_KEY = new ApiKey("deck-key-of-at-least-32-characters");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Nebius's own name for the model. */
    private static final ModelName QWEN = new ModelName("Qwen/Qwen3-30B");
    private static final ModelProfileId QWEN_PROFILE = new ModelProfileId("nebius/Qwen3-30B");
    private static final ModelProfileId LLAMA_PROFILE = new ModelProfileId("nebius/Llama-70B");
    private static final TokenPrices QWEN_PRICES = new TokenPrices(0.1, 0.05, 0.3);
    private static final UpstreamSettings NEBIUS = new UpstreamSettings(
            EXTERNAL,
            "nebius",
            URI.create("http://unused/v1/")
    );
    /** At most one lease at once. */
    private static final ModelProfile CAPPED = new ModelProfile(
            QWEN_PROFILE,
            new ModelName("Qwen3-30B"),
            262144,
            null,
            1,
            QWEN,
            QWEN_PRICES,
            null
    );
    /** No limit, and a load step. */
    private static final ModelProfile UNBOUNDED = new ModelProfile(
            LLAMA_PROFILE,
            new ModelName("Llama-70B"),
            131072,
            Duration.ofSeconds(2),
            null,
            new ModelName("meta/Llama-70B"),
            new TokenPrices(0.2, 0.1, 0.6),
            null
    );
    private static final String CREDENTIAL = "Bearer provider-key";
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse(
            "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"" + "x".repeat(40) + "\"}]}",
            JSON
    );
    private static final String CHUNK = "data: {\"choices\":[{\"delta\":{\"content\":\"" + "y".repeat(20) + "\"}}]}\n\n";
    private static final String USAGE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"prompt_tokens_details\":{\"cached_tokens\":200}}}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    private final ProviderClient providerClient = mock(ProviderClient.class);
    private final ModelProfileRepository modelProfileRepository = mock(
            ModelProfileRepository.class
    );
    private final OpenAiCompatibleServer server = server(NEBIUS);

    private OpenAiCompatibleServer server(final UpstreamSettings upstreamSettings) {
        offer(CAPPED, UNBOUNDED);
        return new OpenAiCompatibleServer(
                new DeckProperties(new ServerName("nebius"), DECK_KEY, 30),
                upstreamSettings,
                modelProfileRepository,
                providerClient,
                JSON
        );
    }

    /** The database offers {@code profiles}, and no other. */
    private void offer(final ModelProfile... profiles) {
        when(modelProfileRepository.profilesOnOffer(any())).thenReturn(List.of(profiles));
        List.of(profiles)
                .forEach(
                        profile -> when(modelProfileRepository.profileOnOffer(eq(profile.id()), any())).thenReturn(Optional.of(profile))
                );
    }

    private LeaseId lease(final ModelProfileId profileId, final String session) {
        return server.acquireLease(profileId, new SessionRef(session)).lease().id();
    }

    /** The provider sends {@code providerEvents}, and the completion is written to a buffer. */
    private String relay(
            final LeaseId leaseId,
            final OpenAiChatStream providerEvents
    ) throws IOException {
        when(providerClient.openChatStream(eq(CREDENTIAL), any(), any()))
                .thenReturn(OpenAiCompatibleChatStream.open(() -> providerEvents));
        final var out = new ByteArrayOutputStream();
        server.openChatStream(leaseId, CREDENTIAL, CHAT_REQUEST).writeTo(out);
        return out.toString(UTF_8);
    }

    private static String errorEvent(final String message) {
        return DeckApiMapper.errorEvent(JSON, message, "upstream_error");
    }

    @Test
    void theProfilesAreTheDatabasesOnTheProvider() {
        final var profiles = server.modelProfiles();
        assertThat(profiles.serverName()).isEqualTo(new ServerName("nebius"));
        assertThat(profiles.implementation()).isEqualTo(Implementation.EXTERNAL);
        final var qwen = profiles.profiles().getFirst();
        assertThat(qwen.id()).isEqualTo(QWEN_PROFILE);
        assertThat(qwen.modelName()).isEqualTo(new ModelName("Qwen3-30B"));
        assertThat(qwen.contextWindow()).isEqualTo(262144);
        assertThat(qwen.provider()).isEqualTo("nebius");
        assertThat(qwen.quantization()).isNull();
        assertThat(qwen.readiness()).isEqualTo(LOADED);
        assertThat(qwen.loadingTimeMs()).isNull();
        assertThat(qwen.prices().cachedInputPerMTok()).isEqualTo(0.05);
        assertThat(qwen.maxLeases()).isEqualTo(1);
        assertThat(profiles.profiles().get(1).loadingTimeMs()).isEqualTo(2000);
        assertThat(profiles.profiles().get(1).maxLeases()).isNull();
    }

    @Test
    void aModelsBudgetCapsItsLeasesAndAnUnboundedOneHasNone() {
        final var held = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThat(server.modelProfiles().profiles().getFirst().activeLeases()).isEqualTo(1);
        assertThatThrownBy(() -> lease(QWEN_PROFILE, "agent-b/s-1"))
                .isInstanceOfSatisfying(LeaseConflictException.class, conflict -> assertThat(conflict.blockers()).containsExactly(held))
                .hasMessage("The instance budget of nebius/Qwen3-30B (1) is in use");
        lease(LLAMA_PROFILE, "agent-a/s-1");
        lease(LLAMA_PROFILE, "agent-b/s-1");
        assertThat(server.modelProfiles().profiles().get(1).activeLeases()).isEqualTo(2);
    }

    @Test
    void aProfileTheProviderDoesntServeIsUnknown() {
        assertThatThrownBy(() -> lease(new ModelProfileId("nebius/none"), "agent-a/s-1"))
                .isInstanceOf(UnknownProfileException.class);
    }

    @Test
    void aChatNeedsACredentialAndAnActiveLease() {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThatThrownBy(() -> server.openChatStream(leaseId, null, CHAT_REQUEST))
                .isInstanceOf(ProviderCredentialMissingException.class);
        assertThatThrownBy(() -> server.openChatStream(leaseId, " ", CHAT_REQUEST))
                .isInstanceOf(ProviderCredentialMissingException.class);
        server.releaseLease(leaseId);
        assertThatThrownBy(() -> server.openChatStream(leaseId, CREDENTIAL, CHAT_REQUEST))
                .isInstanceOf(LeaseInactiveException.class);
    }

    @Test
    void aCompletionIsRelayedAndItsUsageCountsAtTheProfilesPrices() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThat(relay(leaseId, OpenAiChatStreams.of(CHUNK + USAGE + DONE)))
                .isEqualTo(CHUNK + USAGE + DONE);
        verify(providerClient).openChatStream(CREDENTIAL, CAPPED, CHAT_REQUEST);
        assertThat(server.lease(leaseId).usage()).isEqualTo(new TokenUsage(1000, 200, 500, false));
        assertThat(server.state().spendUsd()).isEqualTo(QWEN_PRICES.costUsd(1000, 200, 500));
        assertThat(server.state().provider()).isEqualTo("nebius");
        assertThat(server.state().workers()).isEmpty();
    }

    /**
     * D396: until the local DECK server (#160) is ready, a LOCAL server sits in front of a model server on the
     * operator's machines.
     */
    @Test
    void aLocalServerInFrontOfAModelServerSaysItsLocal() {
        final var omlx = server(
                new UpstreamSettings(LOCAL, "omlx", URI.create("http://127.0.0.1:9191/v1/"))
        );

        assertThat(omlx.modelProfiles().implementation()).isEqualTo(Implementation.LOCAL);
        assertThat(omlx.state().implementation()).isEqualTo(Implementation.LOCAL);
        assertThat(omlx.state().provider()).isEqualTo("omlx");
        assertThat(omlx.modelProfiles().profiles())
                .extracting(OfferedProfile::provider)
                .containsOnly("omlx");
    }

    /** A price that starts later applies to the leases granted from then on, not to those already held. */
    @Test
    void aLeaseKeepsThePricesInForceWhenItWasGranted() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        offer(
                new ModelProfile(
                        QWEN_PROFILE,
                        CAPPED.modelName(),
                        CAPPED.contextWindow(),
                        null,
                        1,
                        QWEN,
                        new TokenPrices(1.0, 1.0, 1.0),
                        null
                )
        );
        relay(leaseId, OpenAiChatStreams.of(CHUNK + USAGE + DONE));
        assertThat(server.state().spendUsd()).isEqualTo(QWEN_PRICES.costUsd(1000, 200, 500));
        assertThat(server.modelProfiles().profiles().getFirst().prices().inputPerMTok())
                .isEqualTo(1.0);
    }

    /**
     * A lease keeps the profile that it was granted for. A chat on the lease needs nothing from the database, even once
     * the profile has left the offer.
     */
    @Test
    void aChatOnAGrantedLeaseUsesTheProfileItWasGranted() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        when(modelProfileRepository.profileOnOffer(any(), any())).thenReturn(empty());
        assertThat(relay(leaseId, OpenAiChatStreams.of(CHUNK + DONE))).isEqualTo(CHUNK + DONE);
        verify(providerClient).openChatStream(CREDENTIAL, CAPPED, CHAT_REQUEST);
    }

    /** A provider that reports no usage gets an estimate: the prompt's characters, and the completion's. */
    @Test
    void aCompletionWithoutUsageIsEstimated() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        relay(leaseId, OpenAiChatStreams.of(CHUNK + DONE));
        assertThat(server.lease(leaseId).usage())
                .isEqualTo(new TokenUsage(TokenEstimates.fromChars(CHAT_REQUEST.promptChars()), 0, TokenEstimates.fromChars(20), true));
    }

    @Test
    void theProvidersOwnErrorEventEndsTheStream() throws IOException {
        final var providerError = "data: {\"error\":{\"message\":\"overloaded\",\"type\":\"server_error\"}}\n\n";
        assertThat(
                relay(
                        lease(QWEN_PROFILE, "agent-a/s-1"),
                        OpenAiChatStreams.of(CHUNK + providerError)
                )
        )
                .isEqualTo(CHUNK + providerError);
    }

    /** #116: once DECK has sent an event, a failure becomes an error event, and the stream ends without [DONE]. */
    @Test
    void aStreamThatFailsAfterAnEventEndsWithAnErrorEvent() throws IOException {
        assertThat(relay(lease(QWEN_PROFILE, "agent-a/s-1"), OpenAiChatStreams.of(CHUNK)))
                .isEqualTo(CHUNK + errorEvent("Provider nebius's stream ended before the completion did"));
        assertThat(
                relay(lease(LLAMA_PROFILE, "agent-a/s-2"), OpenAiChatStreams.breakingAfter(CHUNK))
        )
                .isEqualTo(CHUNK + errorEvent("Provider nebius's stream broke off"));
    }

    /** Before DECK has sent anything, a failure is thrown, so DEALER gets a 502 instead of an empty 200. */
    @Test
    void aStreamThatFailsBeforeAnyEventThrows() {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThatThrownBy(() -> relay(leaseId, OpenAiChatStreams.of("")))
                .isInstanceOf(UpstreamStreamFailedException.class)
                .hasMessage("Provider nebius's stream ended before the completion did");
        assertThatThrownBy(() -> relay(leaseId, OpenAiChatStreams.breakingAfter("")))
                .isInstanceOf(UpstreamStreamFailedException.class)
                .hasMessage("Provider nebius's stream broke off");
    }
}
