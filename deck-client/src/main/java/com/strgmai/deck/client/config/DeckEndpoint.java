package com.strgmai.deck.client.config;

import com.strgmai.types.ApiKey;
import org.jspecify.annotations.Nullable;

/**
 * A DECK server: its base URL, and the DECK key that it requires. It also holds the provider credential to forward with
 * each chat completion, if any (D104).
 *
 * <p>A provider credential is a bearer token, so it holds only what a header can carry ({@link ApiKey#isSendable}). A
 * credential that can't be sent stops DEALER at startup, with a message that never shows the credential (#599).
 */
// TODO(#537): the provider credential gets a type of its own, and the check moves with it
public record DeckEndpoint(String baseUrl, ApiKey apiKey, @Nullable String providerCredential) {
    private static final String UNSENDABLE_CREDENTIAL =
            "The provider credential for the DECK server at %s may hold only visible"
                    + " ASCII characters, from ! to ~, with no space, tab or line break";

    public DeckEndpoint {
        if (providerCredential != null && !ApiKey.isSendable(providerCredential)) {
            throw new IllegalArgumentException(UNSENDABLE_CREDENTIAL.formatted(baseUrl));
        }
    }
}
