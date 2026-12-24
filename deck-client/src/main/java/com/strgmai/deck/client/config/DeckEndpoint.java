package com.strgmai.deck.client.config;

import com.strgmai.types.ApiKey;
import org.jspecify.annotations.Nullable;

/**
 * A DECK server: its base URL, and the DECK key that it requires. It also holds the provider credential to forward with
 * each chat completion, if any (D104).
 */
public record DeckEndpoint(String baseUrl, ApiKey apiKey, @Nullable String providerCredential) {}
