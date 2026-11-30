package ai.strgm.dealer.repository;

import static ai.strgm.dealer.jooq.Tables.CLIENTS;
import static java.time.ZoneOffset.UTC;

import ai.strgm.dealer.api.model.ClientState;
import ai.strgm.dealer.jooq.tables.records.ClientsRecord;
import ai.strgm.dealer.model.ApiKeyHash;
import ai.strgm.dealer.model.Client;
import ai.strgm.dealer.model.ClientUpdate;
import ai.strgm.dealer.model.ManagedClient;
import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.springframework.stereotype.Repository;

/** DEALER's clients, in its {@code clients} table. A client's API key is there only as its {@link ApiKeyHash}. */
@Repository
public class ClientRepository {
    private final DSLContext dslContext;

    public ClientRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /** Inserts a client, unless one with its name exists already: true if it did. */
    public boolean insert(final ManagedClient managedClient, final ApiKeyHash apiKeyHash) {
        final var client = managedClient.client();
        return dslContext.insertInto(CLIENTS)
                .set(CLIENTS.NAME, client.name().value())
                .set(CLIENTS.API_KEY_SHA256, apiKeyHash.bytes())
                .set(CLIENTS.PRIORITY, client.priority().value())
                .set(CLIENTS.EXTERNAL_ROUTING, client.externalRouting())
                .set(CLIENTS.STATE, managedClient.state().getValue())
                .set(CLIENTS.CREATED_AT, offsetDateTime(managedClient.createdAt()))
                .set(CLIENTS.UPDATED_AT, offsetDateTime(managedClient.updatedAt()))
                .onConflict(CLIENTS.NAME)
                .doNothing()
                .execute() == 1;
    }

    public Optional<ManagedClient> find(final ClientName name) {
        return dslContext.selectFrom(CLIENTS)
                .where(CLIENTS.NAME.eq(name.value()))
                .fetchOptional()
                .map(ClientRepository::managedClient);
    }

    /** The client whose API key has this hash. */
    public Optional<ManagedClient> findByApiKeyHash(final ApiKeyHash apiKeyHash) {
        return dslContext.selectFrom(CLIENTS)
                .where(CLIENTS.API_KEY_SHA256.eq(apiKeyHash.bytes()))
                .fetchOptional()
                .map(ClientRepository::managedClient);
    }

    /** Every client, active and disabled, by name. */
    public List<ManagedClient> findAll() {
        return dslContext.selectFrom(CLIENTS)
                .orderBy(CLIENTS.NAME)
                .fetch(ClientRepository::managedClient);
    }

    /** Changes the fields the update sets, and the time the client last changed; empty for a client that isn't there. */
    public Optional<ManagedClient> update(
            final ClientName name,
            final ClientUpdate update,
            final Instant updatedAt
    ) {
        final Map<Field<?>, Object> changes = new LinkedHashMap<>();
        changes.put(CLIENTS.UPDATED_AT, offsetDateTime(updatedAt));
        if (update.priority() != null) {
            changes.put(CLIENTS.PRIORITY, update.priority().value());
        }
        if (update.externalRouting() != null) {
            changes.put(CLIENTS.EXTERNAL_ROUTING, update.externalRouting());
        }
        if (update.state() != null) {
            changes.put(CLIENTS.STATE, update.state().getValue());
        }
        return dslContext.update(CLIENTS)
                .set(changes)
                .where(CLIENTS.NAME.eq(name.value()))
                .returning()
                .fetchOptional()
                .map(ClientRepository::managedClient);
    }

    /** Replaces a client's API key, so the old one stops working; empty for a client that isn't there. */
    public Optional<ManagedClient> replaceApiKey(
            final ClientName name,
            final ApiKeyHash apiKeyHash,
            final Instant updatedAt
    ) {
        return dslContext.update(CLIENTS)
                .set(CLIENTS.API_KEY_SHA256, apiKeyHash.bytes())
                .set(CLIENTS.UPDATED_AT, offsetDateTime(updatedAt))
                .where(CLIENTS.NAME.eq(name.value()))
                .returning()
                .fetchOptional()
                .map(ClientRepository::managedClient);
    }

    private static ManagedClient managedClient(final ClientsRecord clientsRecord) {
        final var client = new Client(
                new ClientName(clientsRecord.getName()),
                new Priority(clientsRecord.getPriority()),
                clientsRecord.getExternalRouting());
        return new ManagedClient(
                client,
                ClientState.fromValue(clientsRecord.getState()),
                clientsRecord.getCreatedAt().toInstant(),
                clientsRecord.getUpdatedAt().toInstant());
    }

    private static OffsetDateTime offsetDateTime(final Instant instant) {
        return instant.atOffset(UTC);
    }
}
