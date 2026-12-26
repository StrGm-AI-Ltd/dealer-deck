package com.strgmai.deck.client;

import static com.strgmai.util.Nulls.mapNullable;
import static java.util.Objects.requireNonNull;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import com.strgmai.deck.api.client.LeasesApi;
import com.strgmai.deck.api.client.MetricsApi;
import com.strgmai.deck.api.client.ModelProfilesApi;
import com.strgmai.deck.api.model.DeckState;
import com.strgmai.deck.api.model.Lease;
import com.strgmai.deck.api.model.LeaseConflict;
import com.strgmai.deck.api.model.LeaseReduction;
import com.strgmai.deck.api.model.LeaseRequest;
import com.strgmai.deck.api.model.ModelProfile;
import com.strgmai.deck.client.config.DeckEndpoint;
import com.strgmai.deck.client.config.DeckTimeouts;
import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.exception.DeckLeaseConflictException;
import com.strgmai.deck.client.exception.DeckLeaseGoneException;
import com.strgmai.deck.client.exception.DeckResponseException;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.deck.client.model.DeckProfile;
import com.strgmai.deck.client.model.DeckProfileState;
import com.strgmai.deck.client.model.DeckProfileState.Reduction;
import com.strgmai.deck.client.model.DeckServerState;
import com.strgmai.deck.client.model.DeckWorker;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import com.strgmai.util.AuthorizationHeaders;
import com.strgmai.util.IdleTimeoutInputStream;
import com.strgmai.util.JsonFields;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A client of one DECK server. It offers the DECK API's features as Java methods that take and return domain types. The
 * methods never take or return the models generated from the DECK OpenAPI document. The client hides the HTTP
 * underneath:
 * <ul>
 * <li>the DECK key, and the provider credential that it forwards with each chat completion;</li>
 * <li>the request and response bodies, built on the HTTP interfaces generated from the DECK OpenAPI document;</li>
 * <li>the mapping between the generated models and the domain types;</li>
 * <li>error statuses, which become {@link DeckResponseException}s;</li>
 * <li>connection failures, which become {@link DeckConnectionException}s;</li>
 * <li>a chat completion's server-sent events, which a {@link DeckChatStream} reads.</li>
 * </ul>
 */
public final class DeckClient {
    /** The error type of DECK's 409 for a chat on a lease that has ended (deck.yaml's chat operation). */
    private static final String LEASE_INACTIVE = "lease_inactive";

    private final String baseUrl;
    private final ModelProfilesApi modelProfilesApi;
    private final LeasesApi leasesApi;
    private final MetricsApi metricsApi;
    private final ChatStreamApi chatStreamApi;
    private final @Nullable String providerAuthorization;
    private final Duration chatIdleTimeout;
    private final ObjectMapper mapper;

    public DeckClient(
            final DeckEndpoint endpoint,
            final DeckTimeouts timeouts,
            final ObjectMapper mapper
    ) {
        this.baseUrl = endpoint.baseUrl();
        final var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(timeouts.connect());
        requests.setReadTimeout(timeouts.read());
        final var apis = proxyFactory(endpoint, requests);
        this.modelProfilesApi = apis.createClient(ModelProfilesApi.class);
        this.leasesApi = apis.createClient(LeasesApi.class);
        this.metricsApi = apis.createClient(MetricsApi.class);
        // a chat completion has timeouts of its own: its response may start only once a model has loaded
        final var chatRequests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeouts.chatConnect()).build()
        );
        // Spring's read timeout is a deadline on the whole response: the chat's cap.
        // The client wraps the answer's stream in an idle timeout.
        chatRequests.setReadTimeout(timeouts.chatMaxDuration());
        this.chatIdleTimeout = timeouts.chatIdle();
        this.chatStreamApi = proxyFactory(endpoint, chatRequests).createClient(ChatStreamApi.class);
        this.providerAuthorization = mapNullable(
                endpoint.providerCredential(),
                AuthorizationHeaders::forProviderCredential
        );
        this.mapper = mapper;
    }

    private static HttpServiceProxyFactory proxyFactory(
            final DeckEndpoint endpoint,
            final ClientHttpRequestFactory requestFactory
    ) {
        final var restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(endpoint.baseUrl())
                .defaultHeader("Authorization", AuthorizationHeaders.forApiKey(endpoint.apiKey()))
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient)).build();
    }

    /** The model profiles that the server offers. */
    public List<DeckProfile> modelProfiles() {
        final var offeredProfiles = call(
                () -> requireNonNull(modelProfilesApi.getModelProfiles().getBody(), "no model profiles in the response")
        );
        return offeredProfiles.getProfiles().stream()
                .map(DeckClient::deckProfile)
                .toList();
    }

    private static DeckProfile deckProfile(final ModelProfile profile) {
        final var prices = profile.getPrices();
        final var reducedProfileIds = profile.getLimitations().getLeaseReductions().stream()
                .map(LeaseReduction::getProfileId)
                .toList();
        return new DeckProfile(profile.getId(), profile.getModel(), profile.getContextWindow(),
                new TokenPrices(prices.getInputPerMTok(), prices.getCachedInputPerMTok(), prices.getOutputPerMTok()), reducedProfileIds);
    }

    private static DeckLease deckLease(final Lease lease) {
        return new DeckLease(
                lease.getId(),
                lease.getState(),
                mapNullable(lease.getReadyAtMs(), Instant::ofEpochMilli)
        );
    }

    /**
     * Acquires a lease on {@code profileId} for {@code sessionRef}. If active leases block the new lease, throws
     * {@link DeckLeaseConflictException}.
     */
    public DeckLease acquireLease(final ModelProfileId profileId, final SessionRef sessionRef) {
        try {
            return deckLease(
                    call(
                            () -> requireNonNull(leasesApi.acquireLease(new LeaseRequest(profileId, sessionRef)).getBody(), "no lease in the response")
                    )
            );
        } catch (DeckResponseException exception) {
            if (exception.status() == CONFLICT.value()) {
                throw new DeckLeaseConflictException(exception.status(), exception.body(),
                        mapper.readValue(exception.body(), LeaseConflict.class).getBlockers());
            }
            throw exception;
        }
    }

    /**
     * A lease, as DECK reports it. Throws {@link DeckLeaseGoneException} if DECK doesn't know the lease, for example
     * after a restart.
     */
    public DeckLease lease(final LeaseId leaseId) {
        try {
            return deckLease(
                    call(
                            () -> requireNonNull(leasesApi.getLease(leaseId).getBody(), "no lease in the response")
                    )
            );
        } catch (DeckResponseException exception) {
            if (exception.status() == NOT_FOUND.value()) {
                throw new DeckLeaseGoneException(exception.status(), exception.body());
            }
            throw exception;
        }
    }

    public void releaseLease(final LeaseId leaseId) {
        call(() -> leasesApi.releaseLease(leaseId));
    }

    public void evictLease(final LeaseId leaseId) {
        call(() -> leasesApi.evictLease(leaseId));
    }

    /** The server's state: what it is, what it has spent, and its profiles and workers. */
    public DeckServerState state() {
        final DeckState deckState = call(
                () -> requireNonNull(metricsApi.getDeckState().getBody(), "no state in the response")
        );
        final var profiles = deckState.getProfiles().stream()
                .map(DeckClient::deckProfileState)
                .toList();
        final var workers = deckState.getWorkers().stream()
                .map(worker -> new DeckWorker(worker.getId(), worker.getLoadedProfile(), worker.getState()))
                .toList();
        return new DeckServerState(
                deckState.getImplementation(),
                deckState.getProvider(),
                deckState.getSpendUsd(),
                profiles,
                workers
        );
    }

    private static DeckProfileState deckProfileState(final ModelProfile profile) {
        final var reductions = profile.getLimitations().getLeaseReductions().stream()
                .map(reduction -> new Reduction(reduction.getProfileId(), reduction.getLeases()))
                .toList();
        return new DeckProfileState(
                profile.getId(),
                profile.getContextWindow(),
                profile.getReadiness(),
                mapNullable(
                        profile.getLoadingTimeMs(),
                        loadingTimeMs -> Duration.ofMillis(loadingTimeMs)
                ),
                profile.getActiveLeases(),
                profile.getMaxLeases(),
                reductions
        );
    }

    /**
     * Opens a streamed chat completion of {@code modelName} on lease {@code leaseId}. It asks DECK to report the tokens
     * used, which the events carry. Close the stream once it's read.
     */
    public DeckChatStream openChatStream(
            final LeaseId leaseId,
            final ModelName modelName,
            final ChatRequest chatRequest
    ) {
        final var deckRequest = (ObjectNode) mapper.readTree(chatRequest.json());
        deckRequest.put("model", modelName.value());
        deckRequest.putObject("stream_options").put("include_usage", true);
        final InputStream events;
        try {
            events = call(
                    () -> chatStreamApi.openChatStream(leaseId, providerAuthorization, deckRequest.toString())
            );
        } catch (DeckResponseException exception) {
            if (leaseGone(exception)) {
                throw new DeckLeaseGoneException(exception.status(), exception.body());
            }
            throw exception;
        }
        // an empty body is a stream that ended at once, before the completion did
        final var answer = events == null ? InputStream.nullInputStream() : events;
        return new DeckChatStream(new IdleTimeoutInputStream(answer, chatIdleTimeout), mapper);
    }

    /**
     * Whether DECK refused a chat because its lease is gone: {@code 404} (unknown), or {@code 409} of type
     * {@code lease_inactive}.
     */
    private boolean leaseGone(final DeckResponseException refusal) {
        return refusal.status() == NOT_FOUND.value()
                || refusal.status() == CONFLICT.value() && LEASE_INACTIVE.equals(errorType(refusal.body()));
    }

    /**
     * The type of DECK's error body. A body that isn't JSON has no type. Such a body isn't DECK's documented error, so
     * it isn't a lease-gone answer either.
     */
    private String errorType(final String deckErrorBody) {
        try {
            return JsonFields.text(mapper.readTree(deckErrorBody).path("error").path("type"));
        } catch (JacksonException exception) {
            return "";
        }
    }

    /** Makes a request, and turns an error status or a connection failure into this client's exceptions. */
    private <T> T call(final Supplier<T> request) {
        // TODO(#211): a RestClientException caused by an IOException, such as a POST whose connection DECK drops after
        // the body, becomes a DeckConnectionException too
        try {
            return request.get();
        } catch (RestClientResponseException exception) {
            throw new DeckResponseException(
                    exception.getStatusCode().value(),
                    exception.getResponseBodyAsString()
            );
        } catch (ResourceAccessException exception) {
            throw new DeckConnectionException(baseUrl, exception);
        }
    }
}
