package com.strgmai.dealer.mapper;

import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.model.DealerSnapshot;
import com.strgmai.dealer.model.DealerSnapshot.ServerStatus;
import com.strgmai.dealer.api.model.ClientInfo;
import com.strgmai.dealer.api.model.DealerState;
import com.strgmai.dealer.api.model.ErrorBody;
import com.strgmai.dealer.api.model.ErrorResponse;
import com.strgmai.dealer.api.model.EvictionEvent;
import com.strgmai.dealer.api.model.Model;
import com.strgmai.dealer.api.model.ModelList;
import com.strgmai.dealer.api.model.QueuedRequest;
import com.strgmai.dealer.api.model.ServerInfo;
import com.strgmai.dealer.api.model.SessionInfo;
import com.strgmai.dealer.model.Eviction;
import com.strgmai.dealer.model.LeaseRequestSnapshot;
import com.strgmai.dealer.model.ListedModel;
import com.strgmai.dealer.model.SessionSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Maps DEALER's domain objects to the models generated from the DEALER OpenAPI document (D144). */
public final class DealerApiMapper {
    private DealerApiMapper() {
    }

    /** {@code createdAt}: every model's {@code created}. */
    public static ModelList modelList(
            final List<ListedModel> listedModels,
            final Instant createdAt
    ) {
        final var models = listedModels.stream()
                .map(listedModel -> new Model(listedModel.modelName(), "model", createdAt.getEpochSecond(), listedModel.ownedBy(),
                        listedModel.deckServer(), listedModel.serverType(), listedModel.contextWindow(), listedModel.virtual()))
                .toList();
        return new ModelList("list", models);
    }

    public static DealerState dealerState(final DealerSnapshot snapshot) {
        final var clients = snapshot.clients().stream()
                .map(DealerApiMapper::clientInfo)
                .toList();
        final var servers = snapshot.servers().stream()
                .map(DealerApiMapper::serverInfo)
                .toList();
        final var queue = snapshot.queue().stream()
                .map(DealerApiMapper::queuedRequest)
                .toList();
        final var sessions = snapshot.sessions().stream()
                .map(DealerApiMapper::sessionInfo)
                .toList();
        final var evictions = snapshot.evictions().stream()
                .map(DealerApiMapper::evictionEvent)
                .toList();
        return new DealerState(clients, servers, queue, sessions, evictions);
    }

    /** The documented error body; {@code param} names the offending field or header, if any. */
    public static ErrorResponse errorResponse(
            final String message,
            final String type,
            final @Nullable String param
    ) {
        return new ErrorResponse(new ErrorBody(message, type).param(param));
    }

    // TODO(#62): report each client's DECK servers and model profiles instead of its external-routing flag
    private static ClientInfo clientInfo(final ClientConfig clientConfig) {
        return new ClientInfo(
                clientConfig.name(),
                clientConfig.priority(),
                clientConfig.externalRouting()
        );
    }

    private static ServerInfo serverInfo(final ServerStatus serverStatus) {
        return new ServerInfo(
                serverStatus.serverName(),
                serverStatus.url(),
                serverStatus.serverType(),
                serverStatus.reachable(),
                serverStatus.profiles()
        );
    }

    private static QueuedRequest queuedRequest(final LeaseRequestSnapshot leaseRequest) {
        return new QueuedRequest(
                leaseRequest.clientName(),
                leaseRequest.sessionId(),
                leaseRequest.modelName(),
                leaseRequest.clientPriority(),
                leaseRequest.requestPriority(),
                leaseRequest.waiting().toMillis(),
                leaseRequest.reservedProfile()
        );
    }

    private static SessionInfo sessionInfo(final SessionSnapshot session) {
        return new SessionInfo(
                session.clientName(),
                session.sessionId(),
                session.modelName(),
                session.deckServer(),
                session.serverType(),
                session.profileId(),
                session.leaseId(),
                session.leaseState(),
                mapNullable(session.leaseAge(), Duration::toMillis),
                session.idle().toMillis(),
                session.inFlight(),
                session.evictPending(),
                session.requests(),
                session.promptTokens(),
                session.cachedTokens(),
                session.completionTokens(),
                session.costUsd()
        );
    }

    private static EvictionEvent evictionEvent(final Eviction eviction) {
        return new EvictionEvent(
                eviction.createdAt().getEpochSecond(),
                eviction.victimClient(),
                eviction.victimSession(),
                eviction.deckServer(),
                eviction.profileId(),
                eviction.byClient(),
                eviction.reason()
        );
    }
}
