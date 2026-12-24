package com.strgmai.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.strgmai.types.ApiKey;
import org.junit.jupiter.api.Test;

/**
 * How API keys and provider credentials are presented in {@code Authorization} headers, and how they are read from
 * them.
 */
class AuthorizationHeadersTest {
    private static final String API_KEY = "deck-key-stub-of-at-least-32-characters";
    private static final String PROVIDER_CREDENTIAL = "provider-key";

    @Test
    void anApiKeyReadsBackFromItsHeader() {
        assertEquals(
                API_KEY,
                AuthorizationHeaders.apiKeyIn(AuthorizationHeaders.forApiKey(new ApiKey(API_KEY)))
        );
    }

    @Test
    void aMissingHeaderOrAnotherSchemePresentsNoApiKey() {
        assertNull(AuthorizationHeaders.apiKeyIn(null));
        assertNull(AuthorizationHeaders.apiKeyIn("Basic ZGVhbGVyOmtleQ=="));
        assertNull(AuthorizationHeaders.apiKeyIn(API_KEY));
    }

    /** The scheme that the DEALER and DECK documents declare, and the one that OpenAI-compatible providers expect. */
    @Test
    void bothAreBearerTokens() {
        assertEquals("Bearer " + API_KEY, AuthorizationHeaders.forApiKey(new ApiKey(API_KEY)));
        assertEquals("Bearer " + API_KEY, AuthorizationHeaders.forBoardKey(API_KEY));
        assertEquals(
                "Bearer " + PROVIDER_CREDENTIAL,
                AuthorizationHeaders.forProviderCredential(PROVIDER_CREDENTIAL)
        );
    }
}
