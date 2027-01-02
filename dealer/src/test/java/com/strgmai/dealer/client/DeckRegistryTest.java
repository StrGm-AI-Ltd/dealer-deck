package com.strgmai.dealer.client;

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
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static com.strgmai.dealer.api.model.ServerType.EXTERNAL;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static java.lang.System.getenv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.dealer.exception.DeckContractBrokenException;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.exception.DeckContractException;
import com.strgmai.deck.client.exception.DeckLeaseGoneException;
import com.strgmai.deck.client.exception.DeckResponseException;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/**
 * The DECK servers that DEALER is configured with, each behind its own client. The test covers profiles, leases and
 * chats, and their failures as DEALER's own failures.
 */
@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class DeckRegistryTest {
    /** DEALER's key for the DECK server, as an {@link ApiKey}. */
    private static final ApiKey DECK_KEY = new ApiKey("deck-key-of-at-least-32-characters");
    /** DEALER's metrics key, as an {@link ApiKey}. */
    private static final ApiKey METRICS_KEY =
            new ApiKey("metrics-key-of-at-least-32-characters");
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
    /** DECK's answer to a lease call that other leases block. */
    private static final String BLOCKED = """
            {"error": {"message": "Profile small-a is blocked by active leases",
                       "type": "lease_conflict", "code": null, "param": null},
             "blockers": ["lease-0"]}""";
    /** A wait before the next lease call that outlasts every test, so no lease call within it reaches the server. */
    private static final Duration LONG_BACKOFF = Duration.ofSeconds(60);
    /** The longest that a test waits for a condition: room for a slow CI run, at no cost when the condition holds. */
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** How often a wait checks its condition. */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(5);

    @RegisterExtension
    static final WireMockExtension DECK = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private DeckRegistry registry(final @Nullable String providerCredentialEnv) {
        return registry(
                DECK.baseUrl(),
                providerCredentialEnv,
                Duration.ofSeconds(1),
                Duration.ofSeconds(30)
        );
    }

    private DeckRegistry registry(
            final String stubUrl,
            final Duration firstLeaseBackoff,
            final Duration maxLeaseBackoff
    ) {
        return registry(stubUrl, null, firstLeaseBackoff, maxLeaseBackoff);
    }

    private DeckRegistry registry(
            final String stubUrl,
            final @Nullable String providerCredentialEnv,
            final Duration firstLeaseBackoff,
            final Duration maxLeaseBackoff
    ) {
        final var servers = List.of(
                new DeckServerConfig(
                        new ServerName("stub"),
                        stubUrl,
                        LOCAL,
                        DECK_KEY,
                        providerCredentialEnv
                ),
                new DeckServerConfig(
                        new ServerName("gone"),
                        "http://127.0.0.1:1",
                        EXTERNAL,
                        DECK_KEY,
                        null
                )
        );
        return new DeckRegistry(
                new DealerProperties(
                        METRICS_KEY,
                        new Timers(
                                10,
                                10,
                                5,
                                5,
                                500,
                                1000,
                                5,
                                (int) firstLeaseBackoff.toMillis(),
                                (int) maxLeaseBackoff.toMillis(),
                                86400
                        ),
                        new Timeouts(1, 5, 1, 60, 1),
                        10,
                        List.of(),
                        servers
                ),
                JSON
        );
    }

    /** DECK servers have no default (#413): without any, DEALER offers no models, and says so at startup. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void withoutDeckServersDealerWarnsAtStartup(final CapturedOutput output) {
        final var registry = new DeckRegistry(
                new DealerProperties(
                        METRICS_KEY,
                        new Timers(10, 10, 5, 5, 500, 1000, 5, 1000, 30000, 86400),
                        new Timeouts(1, 5, 1, 60, 1),
                        10,
                        List.of(),
                        List.of()
                ),
                JSON
        );
        assertThat(registry.profiles()).isEmpty();
        assertThat(output)
                .contains("DEALER has no DECK servers (dealer.servers), so it offers no models");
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
            assertThat(profileRef.profile().id()).isEqualTo(new ModelProfileId("small-a"));
            assertThat(profileRef.key()).isEqualTo("stub/small-a");
            assertThat(profileRef.external()).isFalse();
        });
        assertThat(registry.servers())
                .containsOnlyKeys(new ServerName("stub"), new ServerName("gone"));
        assertThat(registry.servers().get(new ServerName("gone")))
                .isNotNull()
                .satisfies(gone -> assertThat(gone.external()).isTrue());
        assertThat(registry.reachable(new ServerName("stub"))).isTrue();
        assertThat(registry.reachable(new ServerName("gone"))).isFalse();
        assertThat(registry.reachable(new ServerName("unknown"))).isFalse();
        // a refresh replaces the profiles. The unreachable server keeps only its own profiles, so no profile
        // appears twice
        registry.refreshProfiles();
        assertThat(registry.profiles()).hasSize(1);
    }

    /**
     * A server that answers its refresh with an error keeps the profiles that it last offered, so its sessions' leases
     * can still be released. The answer isn't an outage, so the server can still be reached (D430). A run of such
     * answers is logged once, with its cause, and its end once too.
     */
    @Test
    void aServerThatAnswersItsRefreshWithAnErrorKeepsItsLastProfiles(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        DECK.stubFor(get("/model-profiles").willReturn(serverError()));
        final var errorLine = "DECK server stub answered its profile refresh with an error, "
                + "or with a list that DEALER can't read; keeping the profiles it last offered";
        registry.refreshProfiles();
        registry.refreshProfiles();
        assertThat(registry.profiles()).hasSize(1);
        assertThat(registry.reachable(new ServerName("stub"))).isTrue();
        assertThat(occurrences(output, errorLine)).isEqualTo(1);
        assertThat(output.getOut())
                .contains("DeckResponseException: DECK error 500")
                .doesNotContain("DECK server stub can't be reached");
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        registry.refreshProfiles();
        registry.refreshProfiles();
        assertThat(occurrences(output, "DECK server stub answers its profile refresh again"))
                .isEqualTo(1);
    }

    /**
     * A profile id in another form can't come from DECK, since DECK's database refuses it (D432). If one comes anyway,
     * DEALER can't read the list, and counts the refresh as an error: it keeps the server's last profiles.
     */
    @Test
    void aProfileNameInAnotherFormIsARefreshError(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        final var inAnotherForm = PROFILES.replace("\"small-a\"", "\"small a\"");
        DECK.stubFor(get("/model-profiles").willReturn(okJson(inAnotherForm)));
        registry.refreshProfiles();
        assertThat(registry.profiles()).hasSize(1);
        assertThat(registry.profiles().getFirst().profile().id().value()).isEqualTo("small-a");
        assertThat(output.getOut())
                .contains(
                        "DECK server stub answered its profile refresh with an error, "
                                + "or with a list that DEALER can't read"
                );
    }

    private static int occurrences(final CapturedOutput output, final String text) {
        return output.getOut().split(Pattern.quote(text), -1).length - 1;
    }

    @Test
    void aLeaseIsAcquiredReadReleasedAndEvictedOnItsServer() throws LeaseBlockedException {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(LEASE)
                        )
        );
        DECK.stubFor(get("/leases/lease-1").willReturn(okJson(LEASE)));
        DECK.stubFor(delete("/leases/lease-1").willReturn(aResponse().withStatus(204)));
        DECK.stubFor(
                post("/leases/lease-1/evict")
                        .willReturn(okJson(LEASE.replace("\"ready\"", "\"evicted\"")))
        );
        final var registry = registry(null);
        final var profileRef = smallA(registry);
        assertThat(registry.acquireLease(profileRef, SESSION_REF).state()).isEqualTo(READY);
        assertThat(registry.lease(profileRef.serverRef(), new LeaseId("lease-1")).id())
                .isEqualTo(new LeaseId("lease-1"));
        registry.releaseLease(profileRef.serverRef(), new LeaseId("lease-1"));
        registry.evictLease(profileRef.serverRef(), new LeaseId("lease-1"));
        DECK.verify(deleteRequestedFor(urlEqualTo("/leases/lease-1")));
        DECK.verify(postRequestedFor(urlEqualTo("/leases/lease-1/evict")));
    }

    /**
     * DECK's 404 for a lease that's already gone confirms the lease's end. There's nothing left to free, so nothing is
     * retried.
     */
    @Test
    void releasingOrEvictingALeaseThatsGoneIsConfirmed(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var registry = registry(null);
        final var serverRef = smallA(registry).serverRef();
        registry.releaseLease(serverRef, new LeaseId("lease-none"));
        registry.evictLease(serverRef, new LeaseId("lease-none"));
        registry.retryLeaseEnds();
        DECK.verify(1, deleteRequestedFor(urlEqualTo("/leases/lease-none")));
        DECK.verify(1, postRequestedFor(urlEqualTo("/leases/lease-none/evict")));
        assertThat(output.getOut()).doesNotContain("couldn't");
    }

    /**
     * When DECK fails a release or an eviction, the lease stays held on DECK, and DECK never expires the lease. The
     * failure is logged with its cause, and the lease's end is retried until DECK confirms it. When DECK confirms the
     * end, the end is logged again, and isn't retried any more.
     */
    @Test
    void aReleaseOrEvictionDeckFailsIsLoggedAndRetriedUntilDeckConfirmsIt(
            final CapturedOutput output
    ) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                delete("/leases/lease-1")
                        .inScenario("release")
                        .whenScenarioStateIs(STARTED)
                        .willReturn(serverError())
                        .willSetStateTo("up")
        );
        DECK.stubFor(
                delete("/leases/lease-1")
                        .inScenario("release")
                        .whenScenarioStateIs("up")
                        .willReturn(aResponse().withStatus(204))
        );
        DECK.stubFor(
                post("/leases/lease-2/evict")
                        .inScenario("evict")
                        .whenScenarioStateIs(STARTED)
                        .willReturn(serverError())
                        .willSetStateTo("up")
        );
        DECK.stubFor(post("/leases/lease-2/evict").inScenario("evict").whenScenarioStateIs("up")
                .willReturn(okJson(LEASE.replace("lease-1", "lease-2").replace("\"ready\"", "\"evicted\""))));
        final var registry = registry(null);
        final var serverRef = smallA(registry).serverRef();
        registry.releaseLease(serverRef, new LeaseId("lease-1"));
        registry.evictLease(serverRef, new LeaseId("lease-2"));
        assertThat(output.getOut())
                .contains("DECK server stub couldn't release lease lease-1, which it keeps holding; retrying")
                .contains("DECK server stub couldn't evict lease lease-2, which it keeps holding; retrying")
                .contains("DeckResponseException: DECK error 500");
        registry.retryLeaseEnds();
        assertThat(output.getOut())
                .contains("DECK server stub confirmed the release of lease lease-1 on a retry")
                .contains("DECK server stub confirmed the eviction of lease lease-2 on a retry");
        registry.retryLeaseEnds();
        DECK.verify(2, deleteRequestedFor(urlEqualTo("/leases/lease-1")));
        DECK.verify(2, postRequestedFor(urlEqualTo("/leases/lease-2/evict")));
    }

    /**
     * Suppose DECK can't be reached for a release. The release stays queued while DECK stays out of reach. The release
     * is retried until DECK confirms it. The warning is logged once, not on every retry.
     */
    @Test
    void aReleaseDeckCantBeReachedForIsRetriedUntilDeckConfirmsIt(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(delete("/leases/lease-9").inScenario("reset").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("still out of reach"));
        DECK.stubFor(
                delete("/leases/lease-9")
                        .inScenario("reset")
                        .whenScenarioStateIs("still out of reach")
                        .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
                        .willSetStateTo("back")
        );
        DECK.stubFor(
                delete("/leases/lease-9")
                        .inScenario("reset")
                        .whenScenarioStateIs("back")
                        .willReturn(aResponse().withStatus(204))
        );
        final var registry = registry(null);
        registry.releaseLease(smallA(registry).serverRef(), new LeaseId("lease-9"));
        registry.retryLeaseEnds();
        registry.retryLeaseEnds();
        registry.retryLeaseEnds();
        DECK.verify(3, deleteRequestedFor(urlEqualTo("/leases/lease-9")));
        assertThat(
                occurrences(
                        output,
                        "DECK server stub couldn't release lease lease-9, which it keeps holding; retrying"
                )
        )
                .isEqualTo(1);
        assertThat(output.getOut())
                .contains("DeckConnectionException: DECK server at " + DECK.baseUrl() + " unreachable")
                .contains("DECK server stub confirmed the release of lease lease-9 on a retry");
    }

    /**
     * A DECK server that a test stops and starts again. While it's stopped, a call to it is refused, as when DECK is
     * down. The server keeps one port, because a dynamic port changes when the server starts again.
     */
    private static WireMockServer stoppableDeck() throws IOException {
        final int port;
        try (var freePort = new ServerSocket(0)) {
            port = freePort.getLocalPort();
        }
        final var deck = new WireMockServer(wireMockConfig().port(port));
        deck.start();
        deck.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        deck.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(LEASE)
                        )
        );
        return deck;
    }

    /**
     * Suppose a lease call can't reach its server. DEALER then waits before it asks that server for a lease again.
     * Until the wait ends, a lease call fails without calling the server. The server's refresh never failed, so a
     * refresh doesn't end a running wait. The outage is logged once, with its cause (D430).
     */
    @Test
    void aLeaseCallThatCantReachItsServerWaitsBeforeTheNext(
            final CapturedOutput output
    ) throws IOException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(deck.baseUrl(), LONG_BACKOFF, LONG_BACKOFF);
            final var profileRef = smallA(registry);
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class)
                    .hasMessage("DECK server stub unreachable")
                    .hasCauseInstanceOf(DeckConnectionException.class);
            deck.start();
            registry.refreshProfiles();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class)
                    .hasMessageStartingWith(
                            "DECK server stub unreachable; DEALER asks it for a lease again at "
                    )
                    .hasNoCause();
            deck.verify(0, postRequestedFor(urlEqualTo("/leases")));
            final var unreachableLine = "DECK server stub can't be reached; "
                    + "DEALER asks it for a lease again in " + LONG_BACKOFF.toMillis() + " ms";
            assertThat(occurrences(output, unreachableLine)).isEqualTo(1);
            assertThat(output.getOut())
                    .contains(
                            "DeckConnectionException: DECK server at " + deck.baseUrl() + " unreachable"
                    )
                    .doesNotContain("is reachable again");
            assertThat(registry.reachable(new ServerName("stub"))).isFalse();
        } finally {
            deck.stop();
        }
    }

    /**
     * Once the wait ends, a lease call goes to the server again, and a failure waits again. A lease call that the
     * server answers ends the outage, and logs the end once.
     */
    @Test
    void aLeaseCallTriesTheServerAgainOnceTheWaitEnds(
            final CapturedOutput output
    ) throws IOException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(
                    deck.baseUrl(),
                    Duration.ofMillis(1),
                    Duration.ofMillis(2)
            );
            final var profileRef = smallA(registry);
            deck.stop();
            awaitSecondFailedLeaseCall(registry, profileRef);
            deck.start();
            awaitLease(registry, profileRef);
            assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(1);
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(1);
        } finally {
            deck.stop();
        }
    }

    /** Waits until a second lease call fails to connect, after the first call's wait has run out. */
    private static void awaitSecondFailedLeaseCall(
            final DeckRegistry registry,
            final ModelProfileRef profileRef
    ) {
        assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                .hasCauseInstanceOf(DeckConnectionException.class);
        await().atMost(WAIT)
                .pollInterval(POLL_INTERVAL)
                .untilAsserted(
                        () -> assertThatThrownBy(
                                () -> registry.acquireLease(profileRef, SESSION_REF)
                        )
                                .hasCauseInstanceOf(DeckConnectionException.class)
                );
    }

    /** Waits until a lease call gets the lease from the server, past every call that the outage's wait skips. */
    private static void awaitLease(final DeckRegistry registry, final ModelProfileRef profileRef) {
        await().atMost(WAIT)
                .pollInterval(POLL_INTERVAL)
                .ignoreException(DeckUnreachableException.class)
                .untilAsserted(
                        () -> assertThat(registry.acquireLease(profileRef, SESSION_REF).id())
                                .isEqualTo(new LeaseId("lease-1"))
                );
    }

    /**
     * Suppose the refresh sees an outage first, and then a lease call fails too. The outage is logged once, by the
     * refresh. When a later refresh sees the server answer, the lease calls stop waiting, and the end is logged once.
     */
    @Test
    void aRefreshThatSeesTheServerAnswerAgainEndsTheWait(
            final CapturedOutput output
    ) throws IOException, LeaseBlockedException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(deck.baseUrl(), LONG_BACKOFF, LONG_BACKOFF);
            final var profileRef = smallA(registry);
            deck.stop();
            registry.refreshProfiles();
            assertThat(registry.reachable(new ServerName("stub"))).isFalse();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class)
                    .hasCauseInstanceOf(DeckConnectionException.class);
            assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(1);
            deck.start();
            registry.refreshProfiles();
            assertThat(registry.acquireLease(profileRef, SESSION_REF).id())
                    .isEqualTo(new LeaseId("lease-1"));
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(1);
        } finally {
            deck.stop();
        }
    }

    /**
     * Suppose a lease call sees an outage first, and then the refresh fails too. The outage is logged once, by the
     * lease call. A lease call that the server answers ends it, and logs the end once. The refresh after it logs
     * nothing more.
     */
    @Test
    void aRefreshThatFailsAfterALeaseCallDoesntLogTheOutageAgain(
            final CapturedOutput output
    ) throws IOException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(
                    deck.baseUrl(),
                    Duration.ofMillis(1),
                    Duration.ofMillis(1)
            );
            final var profileRef = smallA(registry);
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class);
            registry.refreshProfiles();
            assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(1);
            deck.start();
            awaitLease(registry, profileRef);
            registry.refreshProfiles();
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(1);
        } finally {
            deck.stop();
        }
    }

    /**
     * Suppose a lease call sees a short drop, and no lease call follows. A refresh that answers once the wait has run
     * out ends the outage. So the next outage is logged again (#552's review).
     */
    @Test
    void anOutageThatOnlyALeaseCallSawEndsAtARefreshOnceItsWaitHasRunOut(
            final CapturedOutput output
    ) throws IOException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(
                    deck.baseUrl(),
                    Duration.ofMillis(1),
                    Duration.ofMillis(1)
            );
            final var profileRef = smallA(registry);
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class);
            deck.start();
            await().atMost(WAIT)
                    .pollInterval(POLL_INTERVAL)
                    .untilAsserted(() -> {
                        registry.refreshProfiles();
                        assertThat(registry.reachable(new ServerName("stub"))).isTrue();
                    });
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(1);
            deck.stop();
            registry.refreshProfiles();
            assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(2);
        } finally {
            deck.stop();
        }
    }

    /**
     * A lease call that DECK answers with an error ends the outage: DEALER could connect. A 409 is a blocked lease,
     * and another error is DECK's, with the client's exception as its cause. An answer outside deck.yaml ends the
     * outage too, since DECK answered (#211).
     */
    @Test
    void aLeaseCallThatDeckAnswersWithAnErrorEndsTheOutage(
            final CapturedOutput output
    ) throws IOException {
        final var deck = stoppableDeck();
        try {
            final var registry = registry(
                    deck.baseUrl(),
                    Duration.ofMillis(1),
                    Duration.ofMillis(1)
            );
            final var profileRef = smallA(registry);
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class);
            deck.start();
            deck.stubFor(post("/leases").willReturn(serverError()));
            await().atMost(WAIT)
                    .pollInterval(POLL_INTERVAL)
                    .ignoreException(DeckUnreachableException.class)
                    .untilAsserted(
                            () -> assertThatThrownBy(
                                    () -> registry.acquireLease(profileRef, SESSION_REF)
                            )
                                    .isInstanceOfSatisfying(
                                            DeckErrorException.class,
                                            error -> assertThat(error.deckErrorStatus())
                                                    .isEqualTo(500)
                                    )
                                    .hasCauseInstanceOf(DeckResponseException.class)
                    );
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(1);
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class);
            deck.start();
            deck.stubFor(
                    post("/leases")
                            .willReturn(
                                    aResponse()
                                            .withStatus(409)
                                            .withHeader("Content-Type", "application/json")
                                            .withBody(BLOCKED)
                            )
            );
            await().atMost(WAIT)
                    .pollInterval(POLL_INTERVAL)
                    .ignoreException(DeckUnreachableException.class)
                    .untilAsserted(
                            () -> assertThatThrownBy(
                                    () -> registry.acquireLease(profileRef, SESSION_REF)
                            )
                                    .isInstanceOf(LeaseBlockedException.class)
                    );
            deck.stop();
            assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                    .isInstanceOf(DeckUnreachableException.class);
            deck.start();
            deck.stubFor(post("/leases").willReturn(okJson("{\"id\": ")));
            await().atMost(WAIT)
                    .pollInterval(POLL_INTERVAL)
                    .ignoreException(DeckUnreachableException.class)
                    .untilAsserted(
                            () -> assertThatThrownBy(
                                    () -> registry.acquireLease(profileRef, SESSION_REF)
                            )
                                    .isInstanceOf(DeckContractBrokenException.class)
                    );
            assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(3);
            assertThat(occurrences(output, "DECK server stub is reachable again")).isEqualTo(3);
            assertThat(registry.reachable(new ServerName("stub"))).isTrue();
        } finally {
            deck.stop();
        }
    }

    /**
     * A lease call whose connection DECK drops before it answers starts an outage, as one that can't connect does
     * (D430, amended for #211). DEALER then waits before it asks that server for a lease again.
     */
    @Test
    void aLeaseCallWhoseConnectionDeckDropsStartsAnOutage(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                post("/leases").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        );
        final var registry = registry(DECK.baseUrl(), LONG_BACKOFF, LONG_BACKOFF);
        final var profileRef = smallA(registry);
        assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                .isInstanceOf(DeckUnreachableException.class)
                .hasMessage("DECK server stub unreachable")
                .hasCauseInstanceOf(DeckConnectionException.class);
        assertThat(registry.reachable(new ServerName("stub"))).isFalse();
        assertThat(occurrences(output, "DECK server stub can't be reached;")).isEqualTo(1);
        assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                .isInstanceOf(DeckUnreachableException.class)
                .hasNoCause();
        DECK.verify(1, postRequestedFor(urlEqualTo("/leases")));
    }

    /**
     * An answer outside deck.yaml is DEALER's own exception, with the client's as its cause (#211). It's an answer, so
     * a lease call that gets one starts no outage.
     */
    @Test
    void anAnswerOutsideDeckYamlIsDealersOwnException() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(post("/leases").willReturn(okJson("{\"id\": ")));
        DECK.stubFor(
                get("/leases/lease-1").willReturn(okJson(LEASE.replace("\"ready\"", "\"frozen\"")))
        );
        final var registry = registry(null);
        final var profileRef = smallA(registry);
        assertThatThrownBy(() -> registry.acquireLease(profileRef, SESSION_REF))
                .isInstanceOf(DeckContractBrokenException.class)
                .hasMessage("DECK server stub answered outside deck.yaml")
                .hasCauseInstanceOf(DeckContractException.class);
        assertThat(registry.reachable(new ServerName("stub"))).isTrue();
        assertThatThrownBy(() -> registry.lease(profileRef.serverRef(), new LeaseId("lease-1")))
                .isInstanceOf(DeckContractBrokenException.class)
                .hasCauseInstanceOf(DeckContractException.class);
    }

    /** A release that meets an answer outside deck.yaml is logged and retried, as one that can't connect is (#211). */
    @Test
    void aReleaseThatMeetsAnAnswerOutsideDeckYamlIsRetried(final CapturedOutput output) {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                delete("/leases/lease-9")
                        .inScenario("garbled")
                        .whenScenarioStateIs(STARTED)
                        .willReturn(aResponse().withFault(Fault.RANDOM_DATA_THEN_CLOSE))
                        .willSetStateTo("back")
        );
        DECK.stubFor(
                delete("/leases/lease-9")
                        .inScenario("garbled")
                        .whenScenarioStateIs("back")
                        .willReturn(aResponse().withStatus(204))
        );
        final var registry = registry(null);
        registry.releaseLease(smallA(registry).serverRef(), new LeaseId("lease-9"));
        registry.retryLeaseEnds();
        DECK.verify(2, deleteRequestedFor(urlEqualTo("/leases/lease-9")));
        assertThat(output.getOut())
                .contains(
                        "DECK server stub couldn't release lease lease-9, which it keeps holding; retrying"
                )
                .contains(
                        "DeckContractException: DECK server at " + DECK.baseUrl()
                                + " answered outside deck.yaml"
                )
                .contains("DECK server stub confirmed the release of lease lease-9 on a retry");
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

    /**
     * The provider credential comes from the environment variable that a server names, and DECK gets it as a bearer
     * token.
     */
    @Test
    void aChatForwardsTheServersProviderCredential() throws IOException {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody("data: [DONE]\n\n")
                        )
        );
        final var registry = registry("HOME");
        try (var events = registry.openChatStream(smallA(registry).serverRef(), new LeaseId("lease-1"), new ModelName("stub/small-a"),
                ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON))) {
            assertThat(events.nextEvent()).isNotNull();
        }
        DECK.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("X-Provider-Authorization", equalTo("Bearer " + getenv("HOME"))));
    }

    /**
     * When DECK refuses a chat because the chat's lease is gone, the refusal is a lost lease (#118). The lost lease has
     * the client's exception as its cause.
     */
    @Test
    void aChatOnALeaseDeckNoLongerHasIsALostLease() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Lease lease-1 is released\", \"type\": \"lease_inactive\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        final var registry = registry(null);
        final var chatRequest = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);
        assertThatThrownBy(
                () -> registry.openChatStream(smallA(registry).serverRef(), new LeaseId("lease-1"), new ModelName("stub/small-a"), chatRequest)
        )
                .isInstanceOf(LeaseLostException.class)
                .hasMessage("DECK server stub no longer has lease lease-1")
                .hasCauseInstanceOf(DeckLeaseGoneException.class);
    }

    /**
     * Reading a lease that DECK doesn't know is a lost lease (#118). A server out of reach is unreachable, not an
     * unhandled error. Any other refusal is DECK's, with the client's exception as its cause.
     */
    @Test
    void readingALeaseMapsDecksAnswersToDealersExceptions() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                get("/leases/lease-1")
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Unknown lease: lease-1\", \"type\": \"not_found\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        DECK.stubFor(
                get("/leases/lease-2")
                        .willReturn(
                                aResponse()
                                        .withStatus(401)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Missing or invalid API key\", \"type\": \"authentication_error\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        final var registry = registry(null);
        final var serverRef = smallA(registry).serverRef();
        assertThatThrownBy(() -> registry.lease(serverRef, new LeaseId("lease-1")))
                .isInstanceOf(LeaseLostException.class)
                .hasMessage("DECK server stub no longer has lease lease-1")
                .hasCauseInstanceOf(DeckLeaseGoneException.class);
        assertThatThrownBy(() -> registry.lease(serverRef, new LeaseId("lease-2")))
                .isInstanceOfSatisfying(DeckErrorException.class, error -> assertThat(error.deckErrorStatus()).isEqualTo(401))
                .hasCauseInstanceOf(DeckResponseException.class);
        final var gone = registry.servers().get(new ServerName("gone"));
        assertThat(gone).isNotNull();
        assertThatThrownBy(() -> registry.lease(gone, new LeaseId("lease-1")))
                .isInstanceOf(DeckUnreachableException.class)
                .hasMessage("DECK server gone unreachable")
                .hasCauseInstanceOf(DeckConnectionException.class);
    }

    @Test
    void aChatThatDeckRefusesOrCantTakeIsDealersOwnException() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        final var deckErrorBody = "{\"error\": {\"message\": \"Provider nebius error 400\", \"type\": \"upstream_error\", \"code\": null, \"param\": null}}";
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(400)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(deckErrorBody)
                        )
        );
        final var registry = registry("NO_SUCH_VARIABLE_IN_THE_ENVIRONMENT");
        final var chatRequest = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);
        assertThatThrownBy(() -> registry.openChatStream(smallA(registry).serverRef(), new LeaseId("lease-1"), new ModelName("stub/small-a"), chatRequest))
                .isInstanceOfSatisfying(DeckErrorException.class, error -> {
                    assertThat(error.deckErrorStatus()).isEqualTo(400);
                    assertThat(error.deckErrorBody()).isEqualTo(deckErrorBody);
                })
                .hasCauseInstanceOf(DeckResponseException.class);
        final var gone = registry.servers().get(new ServerName("gone"));
        assertThat(gone).isNotNull();
        assertThatThrownBy(
                () -> registry.openChatStream(gone, new LeaseId("lease-1"), new ModelName("x"), chatRequest)
        )
                .isInstanceOf(DeckUnreachableException.class)
                .hasMessage("DECK server gone unreachable")
                .hasCauseInstanceOf(DeckConnectionException.class);
        DECK.verify(
                postRequestedFor(urlEqualTo("/v1/chat/completions"))
                        .withoutHeader("X-Provider-Authorization")
        );
    }
}
