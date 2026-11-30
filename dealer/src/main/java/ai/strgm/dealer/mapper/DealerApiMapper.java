package ai.strgm.dealer.mapper;

import static ai.strgm.util.Nulls.mapNullable;

import ai.strgm.dealer.api.model.ClientAccount;
import ai.strgm.dealer.api.model.ClientAccountList;
import ai.strgm.dealer.api.model.ClientInfo;
import ai.strgm.dealer.api.model.DealerState;
import ai.strgm.dealer.api.model.ErrorBody;
import ai.strgm.dealer.api.model.ErrorResponse;
import ai.strgm.dealer.api.model.EvictionEvent;
import ai.strgm.dealer.api.model.IssuedApiKey;
import ai.strgm.dealer.api.model.Model;
import ai.strgm.dealer.api.model.ModelList;
import ai.strgm.dealer.api.model.QueuedRequest;
import ai.strgm.dealer.api.model.ServerInfo;
import ai.strgm.dealer.api.model.SessionInfo;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.DealerSnapshot;
import ai.strgm.dealer.model.DealerSnapshot.ServerStatus;
import ai.strgm.dealer.model.Eviction;
import ai.strgm.dealer.model.IssuedKey;
import ai.strgm.dealer.model.LeaseRequestSnapshot;
import ai.strgm.dealer.model.ListedModel;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.dealer.model.SessionSnapshot;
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
    private static ClientInfo clientInfo(final Client client) {
        return new ClientInfo(client.name(), client.priority(), client.externalRouting());
    }

    private static ServerInfo serverInfo(final ServerStatus serverStatus) {
        return new ServerInfo(serverStatus.serverName(), serverStatus.url(), serverStatus.serverType(), serverStatus.reachable(), serverStatus.profiles());
    }

    private static QueuedRequest queuedRequest(final LeaseRequestSnapshot leaseRequest) {
        return new QueuedRequest(leaseRequest.clientName(), leaseRequest.sessionId(), leaseRequest.modelName(), leaseRequest.clientPriority(),
                leaseRequest.requestPriority(), leaseRequest.waiting().toMillis(), leaseRequest.reservedProfile());
    }

    private static SessionInfo sessionInfo(final SessionSnapshot session) {
        return new SessionInfo(session.clientName(), session.sessionId(), session.modelName(), session.deckServer(), session.serverType(),
                session.profileId(), session.leaseId(), session.leaseState(), mapNullable(session.leaseAge(), Duration::toMillis),
                session.idle().toMillis(), session.inFlight(), session.evictPending(), session.requests(), session.promptTokens(),
                session.cachedTokens(), session.completionTokens(), session.costUsd());
    }

    private static EvictionEvent evictionEvent(final Eviction eviction) {
        return new EvictionEvent(eviction.createdAt().getEpochSecond(), eviction.victimClient(), eviction.victimSession(), eviction.deckServer(),
                eviction.profileId(), eviction.byClient(), eviction.reason());
    }

    public static ClientAccount clientAccount(final ManagedClient managedClient) {
        final var client = managedClient.client();
        return new ClientAccount(client.name(), client.priority(), client.externalRouting(), managedClient.state(),
                managedClient.createdAt().getEpochSecond(), managedClient.updatedAt().getEpochSecond());
    }

    public static ClientAccountList clientAccountList(final List<ManagedClient> managedClients) {
        final var clientAccounts = managedClients.stream()
                .map(DealerApiMapper::clientAccount)
                .toList();
        return new ClientAccountList(clientAccounts);
    }

    /** The client, with the key just issued to it: the only response that carries a key. */
    public static IssuedApiKey issuedApiKey(final IssuedKey issuedKey) {
        return new IssuedApiKey(clientAccount(issuedKey.managedClient()), issuedKey.apiKey());
    }
}
