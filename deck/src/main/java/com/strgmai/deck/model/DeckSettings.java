package com.strgmai.deck.model;

import com.strgmai.types.DeckServerId;
import java.net.URI;
import java.util.Currency;
import org.jspecify.annotations.Nullable;

/**
 * A DECK server's settings, which the deployment's own migrations insert (the domain model's {@code deck_settings}).
 * Its type and its currency never change. For an EXTERNAL server, its provider never changes either.
 *
 * @param currency the currency of its prices, limits and costs
 * @param deckServerId DEALER's id for this server, once registered
 * @param catalogueVersion the version of DEALER's catalogue it holds
 * @param leaseListVersion the newest version of DEALER's lease list it has seen
 * @param upstreamProvider an EXTERNAL server's provider
 * @param upstreamBaseUrl an EXTERNAL server's provider's address
 */
public record DeckSettings(
        ServerType serverType,
        Currency currency,
        @Nullable DeckServerId deckServerId,
        @Nullable Long catalogueVersion,
        @Nullable Long leaseListVersion,
        @Nullable String upstreamProvider,
        @Nullable URI upstreamBaseUrl
) {}
