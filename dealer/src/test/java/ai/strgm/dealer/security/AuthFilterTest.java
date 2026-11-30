package ai.strgm.dealer.security;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.config.DealerProperties.Timeouts;
import ai.strgm.dealer.config.DealerProperties.Timers;
import ai.strgm.dealer.service.ClientService;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Who gets in: an active client's key anywhere, the metrics key on /metrics only, and nothing on the open paths. */
class AuthFilterTest {
    private static final String METRICS_KEY = "metrics-key";

    private final ClientService clientService = mock(ClientService.class);
    private final AuthFilter authFilter = new AuthFilter(new DealerProperties(METRICS_KEY, new Timers(15, 10, 90, 150, 500, 1000, 5),
            new Timeouts(2, 10, 5, 5), 50, List.of(), List.of()), clientService);

    /** The filter's response to a request for a path, with an Authorization header if one is given; the chain records it. */
    private Outcome filter(final String path, final @Nullable String authorization) throws Exception {
        final var request = new MockHttpServletRequest("GET", path);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        final var response = new MockHttpServletResponse();
        final var chain = new MockFilterChain();
        authFilter.doFilter(request, response, chain);
        return new Outcome(request, response, chain.getRequest() != null);
    }

    private record Outcome(MockHttpServletRequest request, MockHttpServletResponse response, boolean passedOn) {
    }

    @Test
    void anActiveClientsKeyGetsInAndTheRequestCarriesItsClient() throws Exception {
        when(clientService.authenticate("key-agent-a")).thenReturn(Optional.of(AGENT_A));

        final var outcome = filter("/v1/models", "Bearer key-agent-a");

        assertThat(outcome.passedOn()).isTrue();
        assertThat(outcome.request().getAttribute(AuthFilter.CLIENT_ATTRIBUTE)).isEqualTo(AGENT_A);
    }

    @Test
    void aKeyNoActiveClientHasIsRefused() throws Exception {
        when(clientService.authenticate(any())).thenReturn(Optional.empty());

        final var outcome = filter("/v1/models", "Bearer key-nobody");

        assertThat(outcome.passedOn()).isFalse();
        assertThat(outcome.response().getStatus()).isEqualTo(401);
        assertThat(outcome.response().getContentType()).isEqualTo("application/json");
        assertThat(outcome.response().getContentAsString()).isEqualTo("{\"error\":{\"message\":\"Invalid API key\",\"type\":\"authentication_error\"}}");
    }

    @Test
    void noKeyIsRefused() throws Exception {
        when(clientService.authenticate(null)).thenReturn(Optional.empty());

        assertThat(filter("/v1/models", null).response().getStatus()).isEqualTo(401);
    }

    @Test
    void theMetricsKeyReadsMetricsOnly() throws Exception {
        when(clientService.authenticate(METRICS_KEY)).thenReturn(Optional.empty());

        final var metrics = filter("/metrics/state", "Bearer " + METRICS_KEY);
        assertThat(metrics.passedOn()).isTrue();
        assertThat(metrics.request().getAttribute(AuthFilter.CLIENT_ATTRIBUTE)).isNull();
        assertThat(filter("/v1/models", "Bearer " + METRICS_KEY).response().getStatus()).isEqualTo(401);
    }

    @Test
    void anotherKeyOnMetricsIsRefused() throws Exception {
        when(clientService.authenticate(any())).thenReturn(Optional.empty());

        assertThat(filter("/metrics/state", "Bearer key-nobody").response().getStatus()).isEqualTo(401);
    }

    /** Health, the API documents and Swagger UI are open, and the filter doesn't look at them. */
    @Test
    void theOpenPathsNeedNoKey() throws Exception {
        for (final var path : List.of("/actuator/health", "/swagger-ui/index.html", "/v3/api-docs", "/openapi/dealer.yaml", "/error", "/favicon.ico")) {
            assertThat(filter(path, null).passedOn()).as(path).isTrue();
        }
    }
}
