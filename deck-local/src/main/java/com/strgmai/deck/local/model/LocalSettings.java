package com.strgmai.deck.local.model;

import static com.strgmai.deck.model.ServerType.LOCAL;

import com.strgmai.deck.model.DeckSettings;
import java.util.Currency;

/**
 * A LOCAL server's settings: it runs models on its workers' boards, so its settings say LOCAL and name no provider. The
 * domain model keeps workers on the LOCAL server only.
 *
 * @param currency the currency of its prices, limits and costs
 */
public record LocalSettings(Currency currency) {
    /** The settings of a LOCAL server in {@code settings}; throws if they're another server's, since this one can't run on them. */
    public static LocalSettings of(final DeckSettings settings) {
        if (settings.serverType() != LOCAL) {
            throw new IllegalStateException(
                    "This DECK server runs models on its workers' boards, so its settings must say LOCAL, not "
                            + settings.serverType() + ". Set server_type in deck_settings with a deployment migration"
            );
        }
        if (settings.upstreamProvider() != null || settings.upstreamBaseUrl() != null) {
            throw new IllegalStateException(
                    "This DECK server runs models on its workers' boards, so its settings name no provider: "
                            + "upstream_provider and upstream_base_url in deck_settings are for an OpenAI-compatible "
                            + "DECK server. Leave them empty in the deployment migration"
            );
        }
        return new LocalSettings(settings.currency());
    }
}
