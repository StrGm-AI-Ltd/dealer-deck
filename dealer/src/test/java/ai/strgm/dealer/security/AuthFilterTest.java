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

/**
 * Who gets in: an active client's key anywhere but the client management API, the metrics key on /metrics only, the
 * admin key on /admin only, and no key on the open paths.
 */
class AuthFilterTest {
    private static final String METRICS_KEY = "metrics-key";
    private static final String ADMIN_KEY = "admin-key";

    private final ClientService clientService = mock(ClientService.class);
    private final AuthFilter authFilter = new AuthFilter(new DealerProperties(METRICS_KEY, ADMIN_KEY, new Timers(15, 10, 90, 150, 500, 1000, 5),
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

    @Test
    void theAdminKeyManagesClients() throws Exception {
        final var outcome = filter("/admin/clients", "Bearer " + ADMIN_KEY);

        assertThat(outcome.passedOn()).isTrue();
        assertThat(outcome.request().getAttribute(AuthFilter.CLIENT_ATTRIBUTE)).isNull();
    }

    /** A known key that isn't the admin key is forbidden there, rather than unknown. */
    @Test
    void aClientsKeyOrTheMetricsKeyCantManageClients() throws Exception {
        when(clientService.authenticate("key-agent-a")).thenReturn(Optional.of(AGENT_A));
        when(clientService.authenticate(METRICS_KEY)).thenReturn(Optional.empty());

        final var client = filter("/admin/clients", "Bearer key-agent-a");
        assertThat(client.passedOn()).isFalse();
        assertThat(client.response().getStatus()).isEqualTo(403);
        assertThat(client.response().getContentAsString())
                .isEqualTo("{\"error\":{\"message\":\"This key can't manage clients\",\"type\":\"permission_error\"}}");
        assertThat(filter("/admin/clients/agent-a", "Bearer " + METRICS_KEY).response().getStatus()).isEqualTo(403);
    }

    @Test
    void anUnknownKeyOrNoKeyIsUnauthorizedOnTheClientManagementApi() throws Exception {
        when(clientService.authenticate(any())).thenReturn(Optional.empty());

        assertThat(filter("/admin/clients", "Bearer key-nobody").response().getStatus()).isEqualTo(401);
        assertThat(filter("/admin/clients", null).response().getStatus()).isEqualTo(401);
    }

    @Test
    void theAdminKeyIsntAClientsKey() throws Exception {
        when(clientService.authenticate(ADMIN_KEY)).thenReturn(Optional.empty());

        assertThat(filter("/v1/models", "Bearer " + ADMIN_KEY).response().getStatus()).isEqualTo(401);
    }

    /** Without DEALER_ADMIN_KEY, the admin key is blank, and the client management API refuses everyone, an empty key too. */
    @Test
    void withoutAnAdminKeyTheClientManagementApiRefusesEveryone() throws Exception {
        final var noAdminKey = new AuthFilter(new DealerProperties(METRICS_KEY, "", new Timers(15, 10, 90, 150, 500, 1000, 5),
                new Timeouts(2, 10, 5, 5), 50, List.of(), List.of()), clientService);
        when(clientService.authenticate(any())).thenReturn(Optional.empty());
        final var request = new MockHttpServletRequest("GET", "/admin/clients");
        request.addHeader("Authorization", "Bearer ");
        final var response = new MockHttpServletResponse();
        final var chain = new MockFilterChain();

        noAdminKey.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
    }
}
