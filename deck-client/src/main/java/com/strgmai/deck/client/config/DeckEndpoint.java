package com.strgmai.deck.client.config;

import org.jspecify.annotations.Nullable;

/**
 * A DECK server: its base URL, and the DECK key that it requires. It also holds the provider credential to forward with
 * each chat completion, if any (D104).
 */
public record DeckEndpoint(String baseUrl, String apiKey, @Nullable String providerCredential) {}
