package com.strgmai.dealer.ui.client;

import com.strgmai.deck.client.DeckClient;
import com.strgmai.deck.client.config.DeckEndpoint;
import com.strgmai.deck.client.config.DeckTimeouts;
import com.strgmai.dealer.ui.config.UiProperties;
import com.strgmai.types.ServerName;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** A {@link DeckClient} for each DECK server in the configuration. */
@Component
public class DeckClients {
    private final Map<ServerName, DeckClient> clientsByName = new LinkedHashMap<>();

    public DeckClients(final UiProperties properties, final ObjectMapper mapper) {
        final var connectTimeout = Duration.ofSeconds(properties.connectTimeoutSeconds());
        final var readTimeout = Duration.ofSeconds(properties.readTimeoutSeconds());
        // the view only reads each server's state, so a chat completion's timeouts are the same as the other timeouts
        final var timeouts = new DeckTimeouts(
                connectTimeout,
                readTimeout,
                connectTimeout,
                readTimeout,
                readTimeout
        );
        properties.decks().forEach(deckServerConfig -> clientsByName.put(
                deckServerConfig.name(),
                new DeckClient(
                        new DeckEndpoint(
                                deckServerConfig.url().toString(),
                                deckServerConfig.key(),
                                null
                        ),
                        timeouts,
                        mapper
                )
        ));
    }

    /** Each DECK server's client, by the server's name in the configuration. */
    public Map<ServerName, DeckClient> clientsByName() {
        return clientsByName;
    }
}
