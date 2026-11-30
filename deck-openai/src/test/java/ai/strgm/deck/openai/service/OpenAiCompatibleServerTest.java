package ai.strgm.deck.openai.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.strgm.deck.api.model.Implementation;
import ai.strgm.deck.api.model.Readiness;
import ai.strgm.deck.config.DeckProperties;
import ai.strgm.deck.exception.LeaseConflictException;
import ai.strgm.deck.exception.LeaseInactiveException;
import ai.strgm.deck.exception.ProviderCredentialMissingException;
import ai.strgm.deck.exception.ProviderStreamFailedException;
import ai.strgm.deck.exception.UnknownProfileException;
import ai.strgm.deck.mapper.DeckApiMapper;
import ai.strgm.deck.model.LeaseSnapshot.TokenUsage;
import ai.strgm.deck.model.OfferedProfile.Quantization;
import ai.strgm.deck.openai.client.ProviderChatStream;
import ai.strgm.deck.openai.client.ProviderChatStreams;
import ai.strgm.deck.openai.client.ProviderClient;
import ai.strgm.deck.openai.config.UpstreamProperties;
import ai.strgm.deck.openai.config.UpstreamProperties.UpstreamModel;
import ai.strgm.deck.util.TokenEstimates;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ModelName;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import ai.strgm.types.SessionRef;
import ai.strgm.types.TokenPrices;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The DECK server backed by an OpenAI-compatible provider: its profiles, its lease budgets, its spend and its streams. */
class OpenAiCompatibleServerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ModelName QWEN = new ModelName("Qwen3-30B");
    private static final UpstreamModel CAPPED = new UpstreamModel(QWEN, 262144, 0.1, 0.05, 0.3, 1, "fp8", 8.0);
    private static final UpstreamModel UNBOUNDED = new UpstreamModel(new ModelName("Llama-70B"), 131072, 0.2, 0.1, 0.6, null, null, null);
    private static final ProfileId QWEN_PROFILE = new ProfileId("nebius/Qwen3-30B");
    private static final ProfileId LLAMA_PROFILE = new ProfileId("nebius/Llama-70B");
    private static final String CREDENTIAL = "Bearer provider-key";
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"" + "x".repeat(40) + "\"}]}", JSON);
    private static final String CHUNK = "data: {\"choices\":[{\"delta\":{\"content\":\"" + "y".repeat(20) + "\"}}]}\n\n";
    private static final String USAGE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"prompt_tokens_details\":{\"cached_tokens\":200}}}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    private final ProviderClient providerClient = mock(ProviderClient.class);
    private final OpenAiCompatibleServer server = server(null);

    private OpenAiCompatibleServer server(final @Nullable String idPrefix) {
        final var upstream = new UpstreamProperties("nebius", Implementation.EXTERNAL, "http://unused/v1/", idPrefix, List.of(CAPPED, UNBOUNDED), 10, 5);
        return new OpenAiCompatibleServer(new DeckProperties(new ServerName("nebius"), "deck-key", 30), upstream, providerClient, JSON);
    }

    private LeaseId lease(final ProfileId profileId, final String session) {
        return server.acquireLease(profileId, new SessionRef(session)).lease().id();
    }

    /** The provider sends {@code providerEvents}, and the completion is written to a buffer. */
    private String relay(
            final LeaseId leaseId,
            final ProviderChatStream providerEvents
    ) throws IOException {
        when(providerClient.openChatStream(eq(CREDENTIAL), any(), any())).thenReturn(providerEvents);
        final var out = new ByteArrayOutputStream();
        server.openChatStream(leaseId, CREDENTIAL, CHAT_REQUEST).writeTo(out);
        return out.toString(UTF_8);
    }

    private static String errorEvent(final String message) {
        return DeckApiMapper.errorEvent(JSON, message, "upstream_error");
    }

    @Test
    void theProfilesAreTheProvidersModelsUnderItsName() {
        final var profiles = server.modelProfiles();
        assertThat(profiles.serverName()).isEqualTo(new ServerName("nebius"));
        assertThat(profiles.implementation()).isEqualTo(Implementation.EXTERNAL);
        final var qwen = profiles.profiles().getFirst();
        assertThat(qwen.id()).isEqualTo(QWEN_PROFILE);
        assertThat(qwen.modelName()).isEqualTo(new ModelName("nebius/Qwen3-30B"));
        assertThat(qwen.provider()).isEqualTo("nebius");
        assertThat(qwen.quantization()).isEqualTo(new Quantization("fp8", 8.0));
        assertThat(qwen.readiness()).isEqualTo(Readiness.LOADED);
        assertThat(qwen.maxLeases()).isEqualTo(1);
        assertThat(profiles.profiles().get(1).quantization()).isNull();
        assertThat(profiles.profiles().get(1).maxLeases()).isNull();
    }

    @Test
    void anIdPrefixReplacesTheProvidersName() {
        assertThat(server("cloud:").modelProfiles().profiles().getFirst().id()).isEqualTo(new ProfileId("cloud:Qwen3-30B"));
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
        assertThatThrownBy(() -> lease(new ProfileId("nebius/none"), "agent-a/s-1")).isInstanceOf(UnknownProfileException.class);
    }

    @Test
    void aChatNeedsACredentialAndAnActiveLease() {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThatThrownBy(() -> server.openChatStream(leaseId, null, CHAT_REQUEST)).isInstanceOf(ProviderCredentialMissingException.class);
        assertThatThrownBy(() -> server.openChatStream(leaseId, " ", CHAT_REQUEST)).isInstanceOf(ProviderCredentialMissingException.class);
        server.releaseLease(leaseId);
        assertThatThrownBy(() -> server.openChatStream(leaseId, CREDENTIAL, CHAT_REQUEST)).isInstanceOf(LeaseInactiveException.class);
    }

    @Test
    void aCompletionIsRelayedAndItsUsageCountsAtTheModelsPrices() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThat(relay(leaseId, ProviderChatStreams.of(CHUNK + USAGE + DONE))).isEqualTo(CHUNK + USAGE + DONE);
        assertThat(server.lease(leaseId).usage()).isEqualTo(new TokenUsage(1000, 200, 500, false));
        assertThat(server.state().spendUsd()).isEqualTo(new TokenPrices(0.1, 0.05, 0.3).costUsd(1000, 200, 500));
        assertThat(server.state().provider()).isEqualTo("nebius");
        assertThat(server.state().workers()).isEmpty();
    }

    /** A provider that reports no usage gets an estimate: the prompt's characters, and the completion's. */
    @Test
    void aCompletionWithoutUsageIsEstimated() throws IOException {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        relay(leaseId, ProviderChatStreams.of(CHUNK + DONE));
        assertThat(server.lease(leaseId).usage())
                .isEqualTo(new TokenUsage(TokenEstimates.fromChars(CHAT_REQUEST.promptChars()), 0, TokenEstimates.fromChars(20), true));
    }

    @Test
    void theProvidersOwnErrorEventEndsTheStream() throws IOException {
        final var providerError = "data: {\"error\":{\"message\":\"overloaded\",\"type\":\"server_error\"}}\n\n";
        assertThat(relay(lease(QWEN_PROFILE, "agent-a/s-1"), ProviderChatStreams.of(CHUNK + providerError))).isEqualTo(CHUNK + providerError);
    }

    /** #116: once DECK has sent an event, a failure becomes an error event, and the stream ends without [DONE]. */
    @Test
    void aStreamThatFailsAfterAnEventEndsWithAnErrorEvent() throws IOException {
        assertThat(relay(lease(QWEN_PROFILE, "agent-a/s-1"), ProviderChatStreams.of(CHUNK)))
                .isEqualTo(CHUNK + errorEvent("Provider nebius's stream ended before the completion did"));
        assertThat(relay(lease(LLAMA_PROFILE, "agent-a/s-2"), ProviderChatStreams.breakingAfter(CHUNK)))
                .isEqualTo(CHUNK + errorEvent("Provider nebius's stream broke off"));
    }

    /** Before DECK has sent anything, a failure is thrown, so DEALER gets a 502 instead of an empty 200. */
    @Test
    void aStreamThatFailsBeforeAnyEventThrows() {
        final var leaseId = lease(QWEN_PROFILE, "agent-a/s-1");
        assertThatThrownBy(() -> relay(leaseId, ProviderChatStreams.of(""))).isInstanceOf(ProviderStreamFailedException.class)
                .hasMessage("Provider nebius's stream ended before the completion did");
        assertThatThrownBy(() -> relay(leaseId, ProviderChatStreams.breakingAfter(""))).isInstanceOf(ProviderStreamFailedException.class)
                .hasMessage("Provider nebius's stream broke off");
    }
}
