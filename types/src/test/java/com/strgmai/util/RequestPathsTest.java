package com.strgmai.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The paths that DEALER and DECK let through without a key: matched whole, never by a prefix of the text (#530). */
class RequestPathsTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "/actuator/health",
            "/actuator/health/liveness",
            "/swagger-ui.html",
            "/swagger-ui/index.html",
            "/v3/api-docs",
            "/v3/api-docs/swagger-config",
            "/v3/api-docs.yaml",
            "/openapi/dealer.yaml"
    })
    void healthSwaggerUiAndTheDocumentsAreOpen(final String rawPath) {
        assertThat(RequestPaths.isOpen(rawPath)).isTrue();
    }

    /**
     * A path that only starts with an open one's text, or isn't plain, isn't open. A direct request for the error page
     * isn't either: an error dispatch reaches it without the filter.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "/v1/models",
            "/error",
            "/favicon.ico",
            "/actuator",
            "/actuator/env",
            "/actuatorx/health",
            "/openapix/dealer.yaml",
            "/swagger-uix",
            "/actuator/health/../../v1/models",
            "/openapi/../v1/models",
            "/openapi/.well-known",
            "/openapi/%2e%2e/v1/models",
            "/actuator/health;x/../../v1/models",
            "/openapi//dealer.yaml",
            "/openapi/\\..\\..\\v1\\models"
    })
    void anyOtherPathNeedsAKey(final String rawPath) {
        assertThat(RequestPaths.isOpen(rawPath)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/metrics", "/metrics/state"})
    void aPlainPathUnderTheTreeIsInIt(final String rawPath) {
        assertThat(RequestPaths.isPlainPathUnder(rawPath, "/metrics")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/metricsx",
            "/metrics/../v1/models",
            "/metrics;x/state",
            "/metrics/%73tate",
            "/v1/models"
    })
    void aPathOutsideTheTreeOrNotPlainIsntInIt(final String rawPath) {
        assertThat(RequestPaths.isPlainPathUnder(rawPath, "/metrics")).isFalse();
    }
}
