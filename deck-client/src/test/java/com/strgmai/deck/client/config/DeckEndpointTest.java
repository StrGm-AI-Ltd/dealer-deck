package com.strgmai.deck.client.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.ApiKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A DECK server's endpoint takes only a provider credential that a header can carry, and never shows it (#599). */
class DeckEndpointTest {
    private static final String BASE_URL = "http://localhost:8082";
    private static final ApiKey DECK_KEY = new ApiKey("0123456789abcdef0123456789abcdef");
    private static final String PROVIDER_CREDENTIAL = "provider-credential-0123456789";

    /** The message names the server, and its exact text shows that it never repeats the credential. */
    @ParameterizedTest
    @ValueSource(strings = {
            PROVIDER_CREDENTIAL + "\n",
            "provider credential",
            "provider\tcredential"
    })
    void aCredentialThatAHeaderCantCarryIsRefused(final String providerCredential) {
        assertThatThrownBy(() -> new DeckEndpoint(BASE_URL, DECK_KEY, providerCredential))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "The provider credential for the DECK server at http://localhost:8082 may hold only visible"
                                + " ASCII characters, from ! to ~, with no space, tab or line break"
                );
    }

    @Test
    void aSendableCredentialOrNoneIsTaken() {
        assertThat(new DeckEndpoint(BASE_URL, DECK_KEY, PROVIDER_CREDENTIAL).providerCredential())
                .isEqualTo(PROVIDER_CREDENTIAL);
        assertThat(new DeckEndpoint(BASE_URL, DECK_KEY, null).providerCredential()).isNull();
    }
}
