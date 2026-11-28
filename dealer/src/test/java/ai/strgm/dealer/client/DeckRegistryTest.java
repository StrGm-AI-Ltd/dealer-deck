package ai.strgm.dealer.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.strgm.dealer.api.model.ServerType;
import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.config.DealerProperties.DeckServerConfig;
import ai.strgm.dealer.config.DealerProperties.Timeouts;
import ai.strgm.dealer.config.DealerProperties.Timers;
import ai.strgm.dealer.exception.DeckErrorException;
import ai.strgm.dealer.exception.DeckUnreachableException;
import ai.strgm.dealer.exception.LeaseBlockedException;
import ai.strgm.dealer.model.ModelProfileRef;
import ai.strgm.deck.api.model.LeaseState;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ModelName;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import ai.strgm.types.SessionRef;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

/** The DECK servers DEALER is configured with, each behind its own client: profiles, leases and chats, and their failures as DEALER's own. */
class DeckRegistryTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PROFILES = """
            {"server": "stub", "implementation": "stub", "profiles": [
              {"id": "small-a", "model": "stub/small-a", "provider": null, "contextWindow": 32768, "quantization": null, "readiness": "loaded",
               "loadingTimeMs": null, "limitations": {"leaseReductions": [{"profileId": "large", "leases": 1}]},
               "prices": {"inputPerMTok": 0, "cachedInputPerMTok": 0, "outputPerMTok": 0}, "maxLeases": 1, "activeLeases": 0, "speeds": []}]}""";
    private static final String LEASE = """
            {"id": "lease-1", "profileId": "small-a", "sessionRef": "agent-a/s-1", "state": "ready", "createdAtMs": 1000, "readyAtMs": 2000,
             "usage": {"promptTokens": 0, "cachedTokens": 0, "completionTokens": 0, "estimated": false}}""";
    private static final SessionRef SESSION_REF = new SessionRef("agent-a/s-1");

    @RegisterExtension
    static final WireMockExtension DECK = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private DeckRegistry registry(final @Nullable String providerCredentialEnv) {
        final var servers = List.of(
                new DeckServerConfig(new ServerName("stub"), DECK.baseUrl(), ServerType.LOCAL, "deck-key", providerCredentialEnv),
                new DeckServerConfig(new ServerName("gone"), "http://127.0.0.1:1", ServerType.EXTERNAL, "deck-key", null));
        return new DeckRegistry(new DealerProperties("metrics-key", new Timers(10, 10, 5, 5, 500, 1000, 5), new Timeouts(1, 2, 1, 1), 10, List.of(), servers), JSON);
    }

    private ModelProfileRef smallA(final DeckRegistry registry) {
        return registry.profiles().getFirst();
    }

    @Test
    void theProfilesAreEveryReachableServersAndAnUnreachableServerIsReportedSo() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        assertThat(registry.profiles()).singleElement().satisfies(profileRef -> {
            assertThat(profileRef.serverRef().name()).isEqualTo(new ServerName("stub"));
            assertThat(profileRef.profile().id()).isEqualTo(new ProfileId("small-a"));
            assertThat(profileRef.key()).isEqualTo("stub/small-a");
            assertThat(profileRef.external()).isFalse();
        });
        assertThat(registry.servers()).containsOnlyKeys(new ServerName("stub"), new ServerName("gone"));
        assertThat(registry.servers().get(new ServerName("gone"))).isNotNull().satisfies(gone -> assertThat(gone.external()).isTrue());
        assertThat(registry.reachable(new ServerName("stub"))).isTrue();
        assertThat(registry.reachable(new ServerName("gone"))).isFalse();
        assertThat(registry.reachable(new ServerName("unknown"))).isFalse();
        // a refresh replaces the profiles; the unreachable server keeps only its own, so nothing doubles
        registry.refreshProfiles();
        assertThat(registry.profiles()).hasSize(1);
    }

    /** A server that stops answering keeps the profiles it last offered, so its sessions' leases can still be released. */
    @Test
    void aServerThatStopsAnsweringKeepsItsLastProfiles() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        DECK.stubFor(get("/model-profiles").willReturn(serverError()));
        registry.refreshProfiles();
        assertThat(registry.profiles()).hasSize(1);
        assertThat(registry.reachable(new ServerName("stub"))).isFalse();
    }

    @Test
    void aLeaseIsAcquiredReadReleasedAndEvictedOnItsServer() throws LeaseBlockedException {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(post("/leases").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json").withBody(LEASE)));
        DECK.stubFor(get("/leases/lease-1").willReturn(okJson(LEASE)));
        DECK.stubFor(delete("/leases/lease-1").willReturn(aResponse().withStatus(204)));
        DECK.stubFor(post("/leases/lease-1/evict").willReturn(okJson(LEASE.replace("\"ready\"", "\"evicted\""))));
        final var registry = registry(null);
        final var profileRef = smallA(registry);
        assertThat(registry.acquireLease(profileRef, SESSION_REF).state()).isEqualTo(LeaseState.READY);
        assertThat(registry.lease(profileRef.serverRef(), new LeaseId("lease-1")).id()).isEqualTo(new LeaseId("lease-1"));
        registry.releaseLease(profileRef.serverRef(), new LeaseId("lease-1"));
        registry.evictLease(profileRef.serverRef(), new LeaseId("lease-1"));
        DECK.verify(deleteRequestedFor(urlEqualTo("/leases/lease-1")));
        DECK.verify(postRequestedFor(urlEqualTo("/leases/lease-1/evict")));
    }

    /** Releasing or evicting a lease that's already gone is no failure: there's nothing left to free. */
    @Test
    void releasingOrEvictingALeaseThatsGoneIsQuiet() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        final var serverRef = smallA(registry).serverRef();
        registry.releaseLease(serverRef, new LeaseId("lease-none"));
        registry.evictLease(serverRef, new LeaseId("lease-none"));
    }

    @Test
    void aBlockedLeaseNamesItsBlockers() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(post("/leases").willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody("""
                {"error": {"message": "Profile small-a is blocked by active leases", "type": "lease_conflict", "code": null, "param": null},
                 "blockers": ["lease-0"]}""")));
        final var registry = registry(null);
        assertThatThrownBy(() -> registry.acquireLease(smallA(registry), SESSION_REF))
                .isInstanceOfSatisfying(LeaseBlockedException.class, blocked -> assertThat(blocked.blockers()).containsExactly(new LeaseId("lease-0")))
                .hasMessage("blocked by [lease-0]");
    }

    /** The provider credential comes from the environment variable a server names, and DECK gets it as a bearer token. */
    @Test
    void aChatForwardsTheServersProviderCredential() throws IOException {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(post("/v1/chat/completions").willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody("data: [DONE]\n\n")));
        final var registry = registry("HOME");
        try (var events = registry.openChatStream(smallA(registry).serverRef(), new LeaseId("lease-1"), new ModelName("stub/small-a"),
                ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON))) {
            assertThat(events.nextEvent()).isNotNull();
        }
        DECK.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("X-Provider-Authorization", equalTo("Bearer " + System.getenv("HOME"))));
    }

    @Test
    void aChatThatDeckRefusesOrCantTakeIsDealersOwnException() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var deckErrorBody = "{\"error\": {\"message\": \"Lease lease-1 is evicted\", \"type\": \"lease_inactive\", \"code\": null, \"param\": null}}";
        DECK.stubFor(post("/v1/chat/completions").willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody(deckErrorBody)));
        final var registry = registry("NO_SUCH_VARIABLE_IN_THE_ENVIRONMENT");
        final var chatRequest = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);
        assertThatThrownBy(() -> registry.openChatStream(smallA(registry).serverRef(), new LeaseId("lease-1"), new ModelName("stub/small-a"), chatRequest))
                .isInstanceOfSatisfying(DeckErrorException.class, error -> {
                    assertThat(error.deckErrorStatus()).isEqualTo(409);
                    assertThat(error.deckErrorBody()).isEqualTo(deckErrorBody);
                });
        final var gone = registry.servers().get(new ServerName("gone"));
        assertThat(gone).isNotNull();
        assertThatThrownBy(() -> registry.openChatStream(gone, new LeaseId("lease-1"), new ModelName("x"), chatRequest))
                .isInstanceOf(DeckUnreachableException.class)
                .hasMessage("DECK server gone unreachable");
        DECK.verify(postRequestedFor(urlEqualTo("/v1/chat/completions")).withoutHeader("X-Provider-Authorization"));
    }
}
