package com.strgmai.dealer.ui.client;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.api.model.Implementation.STUB;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.dealer.ui.config.UiProperties.DeckServerConfig;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ServerName;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

/** Each configured DECK server gets its own client, with its own URL and key, in the configuration's order. */
class DeckClientsTest {
    /** The stub DECK server's key. */
    private static final ApiKey STUB_KEY = new ApiKey("deck-key-stub-of-at-least-32-characters");
    /** The Nebius DECK server's key. */
    private static final ApiKey NEBIUS_KEY =
            new ApiKey("deck-key-nebius-of-at-least-32-characters");
    /** A port that nothing listens on, so a connection to it is refused at once. */
    private static final String CLOSED_URL = "http://127.0.0.1:1";
    private static final ServerName STUB_SERVER = new ServerName("stub");
    private static final ServerName NEBIUS_SERVER = new ServerName("nebius");

    @RegisterExtension
    static final WireMockExtension DECK = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @Test
    void eachDeckServerHasItsOwnClient() {
        DECK.stubFor(get("/metrics/state")
                .withHeader("Authorization", equalTo("Bearer " + STUB_KEY.value()))
                .willReturn(okJson("""
                {"server": "stub", "implementation": "stub", "provider": null, "workers": [], "spendUsd": 0, "leases": [], "profiles": []}""")));
        final var deckClients = new DeckClients(DealerClientTest.properties("http://localhost:8080",
                List.of(
                        new DeckServerConfig(STUB_SERVER, URI.create(DECK.baseUrl()), STUB_KEY),
                        new DeckServerConfig(NEBIUS_SERVER, URI.create(CLOSED_URL), NEBIUS_KEY)
                )),
                JsonMapper.builder().build());
        assertThat(deckClients.clientsByName().keySet())
                .containsExactly(STUB_SERVER, NEBIUS_SERVER);
        final var stubClient = requireNonNull(
                deckClients.clientsByName().get(STUB_SERVER),
                "the stub server is configured"
        );
        final var nebiusClient = requireNonNull(
                deckClients.clientsByName().get(NEBIUS_SERVER),
                "the nebius server is configured"
        );
        assertThat(stubClient.state().implementation()).isEqualTo(STUB);
        assertThatThrownBy(nebiusClient::state).isInstanceOf(DeckConnectionException.class);
    }
}
