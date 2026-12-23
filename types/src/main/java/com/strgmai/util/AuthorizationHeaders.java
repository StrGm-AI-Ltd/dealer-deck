package com.strgmai.util;

import com.strgmai.types.ApiKey;
import org.jspecify.annotations.Nullable;

/**
 * The values of {@code Authorization} headers. This class is the one place that knows how an API key or a provider
 * credential is presented. So another authentication scheme changes only this class. An API key and a provider
 * credential are both bearer tokens today (RFC 6750).
 */
public final class AuthorizationHeaders {
    private static final String BEARER_PREFIX = "Bearer ";

    private AuthorizationHeaders() {}

    /** How one of our services presents its API key to another: DEALER to DECK, the DEALER UI to both. */
    public static String forApiKey(final ApiKey apiKey) {
        return BEARER_PREFIX + apiKey.value();
    }

    /**
     * How the LOCAL DECK server presents a key read from a file on the boards: a worker's key, or an inference key.
     * Those keys stay text, checked only for being non-empty.
     */
    // TODO(#537): the boards' file keys get a type of their own
    public static String forBoardKey(final String boardKey) {
        return BEARER_PREFIX + boardKey;
    }

    /** The API key that an {@code Authorization} header presents, or null if it's missing or uses another scheme. */
    public static @Nullable String apiKeyIn(final @Nullable String authorization) {
        return authorization != null && authorization.startsWith(BEARER_PREFIX) ? authorization.substring(BEARER_PREFIX.length()) : null;
    }

    /** How an OpenAI-compatible provider expects its API key, which DEALER forwards through DECK (D104). */
    public static String forProviderCredential(final String providerCredential) {
        return BEARER_PREFIX + providerCredential;
    }
}
