package ai.strgm.dealer.ui.client;

import static ai.strgm.util.Nulls.mapNullable;
import static java.util.Objects.requireNonNull;

import ai.strgm.dealer.api.client.MetricsApi;
import ai.strgm.dealer.api.model.EvictionEvent;
import ai.strgm.dealer.api.model.QueuedRequest;
import ai.strgm.dealer.api.model.SessionInfo;
import ai.strgm.dealer.ui.config.UiProperties;
import ai.strgm.dealer.ui.model.ConfiguredClient;
import ai.strgm.dealer.ui.model.DealerSnapshot;
import ai.strgm.dealer.ui.model.Eviction;
import ai.strgm.dealer.ui.model.LeaseRequestSnapshot;
import ai.strgm.dealer.ui.model.SessionSnapshot;
import ai.strgm.util.AuthorizationHeaders;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * A client of DEALER's metrics API, built on the HTTP interface generated from the DEALER OpenAPI document. It returns
 * DEALER's state as the DEALER UI's own records, never the generated models.
 */
@Component
public class DealerClient {
    private final MetricsApi metricsApi;

    public DealerClient(final UiProperties properties) {
        final var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(properties.connectTimeoutSeconds()));
        requests.setReadTimeout(Duration.ofSeconds(properties.readTimeoutSeconds()));
        final var restClient = RestClient.builder().requestFactory(requests).baseUrl(properties.dealer().url())
                .defaultHeader("Authorization", AuthorizationHeaders.forApiKey(properties.dealer().key())).build();
        metricsApi = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient)).build().createClient(MetricsApi.class);
    }

    /** DEALER's state: its sessions, queue, evictions and clients. */
    public DealerSnapshot state() {
        final var dealerState = requireNonNull(metricsApi.getDealerState().getBody(), "no state in the response");
        final var sessions = dealerState.getSessions().stream()
                .map(DealerClient::sessionSnapshot)
                .toList();
        final var queue = dealerState.getQueue().stream()
                .map(DealerClient::leaseRequestSnapshot)
                .toList();
        final var evictions = dealerState.getEvictions().stream()
                .map(DealerClient::eviction)
                .toList();
        final var clients = dealerState.getClients().stream()
                .map(client -> new ConfiguredClient(client.getName(), client.getPriority(), client.getExternalRouting()))
                .toList();
        return new DealerSnapshot(sessions, queue, evictions, clients);
    }

    private static SessionSnapshot sessionSnapshot(final SessionInfo session) {
        return new SessionSnapshot(session.getClient(), session.getSessionId(), session.getModel(), session.getDeckServer(), session.getServerType(),
                session.getProfileId(), session.getLeaseState(), mapNullable(session.getLeaseAgeMs(), Duration::ofMillis),
                Duration.ofMillis(session.getIdleMs()), session.getRequests(), session.getPromptTokens(), session.getCachedTokens(),
                session.getCompletionTokens(), session.getCostUsd());
    }

    private static LeaseRequestSnapshot leaseRequestSnapshot(final QueuedRequest queuedRequest) {
        return new LeaseRequestSnapshot(queuedRequest.getClient(), queuedRequest.getSessionId(), queuedRequest.getModel(), queuedRequest.getClientPriority(),
                queuedRequest.getRequestPriority(), Duration.ofMillis(queuedRequest.getWaitingMs()), queuedRequest.getReservedProfile());
    }

    private static Eviction eviction(final EvictionEvent evictionEvent) {
        return new Eviction(Instant.ofEpochSecond(evictionEvent.getCreatedAt()), evictionEvent.getVictimClient(),
                evictionEvent.getVictimSession(), evictionEvent.getDeckServer(), evictionEvent.getProfileId(), evictionEvent.getByClient(),
                evictionEvent.getReason());
    }

}
