package com.strgmai.deck.openai.model;

import com.strgmai.deck.model.DeckSettings;
import com.strgmai.deck.model.ServerType;
import java.net.URI;

/**
 * Where this server sends its requests, read from its settings. For an EXTERNAL server, it's the OpenAI-compatible
 * provider, such as Nebius. Until the local DECK server (#160) is ready, a LOCAL server sits in front of a model server
 * on the operator's own machines. The upstream is then that model server, such as oMLX (D396).
 *
 * @param serverType whether the server is EXTERNAL or LOCAL
 * @param provider the provider's name, for example {@code nebius} or {@code omlx}
 * @param baseUrl the provider's address
 */
public record UpstreamSettings(ServerType serverType, String provider, URI baseUrl) {
    /** The upstream in {@code settings}. Throws if the settings have none, since this server needs one to run. */
    public static UpstreamSettings of(final DeckSettings settings) {
        if (settings.upstreamProvider() == null || settings.upstreamBaseUrl() == null) {
            throw new IllegalStateException(
                    "An OpenAI-compatible DECK server sends its requests to the provider in its settings. " + "Set upstream_provider and upstream_base_url in deck_settings with a deployment migration"
            );
        }
        return new UpstreamSettings(
                settings.serverType(),
                settings.upstreamProvider(),
                settings.upstreamBaseUrl()
        );
    }
}
