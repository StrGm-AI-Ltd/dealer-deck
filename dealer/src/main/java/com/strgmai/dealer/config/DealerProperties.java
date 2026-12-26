package com.strgmai.dealer.config;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ClientName;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * DEALER's configuration; {@code evictionHistory} is how many eviction events {@code /metrics/state} keeps. No key has
 * a default (#413): a missing or short key stops DEALER at startup. Each record binds its key as text, so that a
 * refused key is never printed (#534). Each client's key is its own: two clients with one key, or a client with the
 * metrics key, stop DEALER too. So do two servers whose names are equal when case is ignored (#562).
 */
@ConfigurationProperties("dealer")
public record DealerProperties(
        ApiKey metricsKey,
        Timers timers,
        Timeouts timeouts,
        int evictionHistory,
        List<ClientConfig> clients,
        List<DeckServerConfig> servers
) {
    /** The configuration's form: the metrics key bound as text. */
    @ConstructorBinding
    public DealerProperties(
            final @Nullable String metricsKey,
            final Timers timers,
            final Timeouts timeouts,
            final int evictionHistory,
            final List<ClientConfig> clients,
            final List<DeckServerConfig> servers
    ) {
        this(
                ApiKey.fromConfiguration(metricsKey, "dealer.metrics-key is missing"),
                timers,
                timeouts,
                evictionHistory,
                clients,
                servers
        );
    }

    public DealerProperties {
        // a request is served as the first client with its key, so a shared key would serve one client as another
        final var clientNamesByKey = clients.stream()
                .collect(groupingBy(
                        ClientConfig::key,
                        LinkedHashMap::new,
                        mapping(ClientConfig::name, toList())
                ));
        clientNamesByKey.values()
                .stream()
                .filter(namesOfOneKey -> namesOfOneKey.size() > 1)
                .findFirst()
                .ifPresent(namesOfOneKey -> {
                    final var clientNames = namesOfOneKey.stream()
                            .map(ClientName::toString)
                            .collect(joining(" and "));
                    throw new IllegalArgumentException(
                            "dealer.clients gives " + clientNames + " the same key"
                    );
                });
        clients.stream()
                .filter(clientConfig -> clientConfig.key().equals(metricsKey))
                .findFirst()
                .ifPresent(clientConfig -> {
                    throw new IllegalArgumentException(
                            "dealer.clients gives " + clientConfig.name() + " the metrics key"
                    );
                });
        // DEALER finds a server by its name, so a second server with the same name would replace the first. The
        // domain model makes names unique when case is ignored (D306, #562)
        final var serverNamesByComparedName = servers.stream()
                .collect(groupingBy(
                        serverConfig -> comparedName(serverConfig.name().value()),
                        LinkedHashMap::new,
                        mapping(DeckServerConfig::name, toList())
                ));
        serverNamesByComparedName.values()
                .stream()
                .filter(namesOfServersWithOneName -> namesOfServersWithOneName.size() > 1)
                .findFirst()
                .ifPresent(namesOfServersWithOneName -> {
                    final var serverNames = namesOfServersWithOneName.stream()
                            .map(ServerName::toString)
                            .collect(joining(" and "));
                    throw new IllegalArgumentException(
                            "dealer.servers gives " + serverNames
                                    + " one name: each server needs its own, even when case is ignored"
                    );
                });
    }

    /** A name as the domain model compares names, with case ignored (D306). */
    private static String comparedName(final String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * A client: its API key, its priority (1–100) and whether it may use external servers (D79). Only this priority
     * decides evictions. A request's own priority only orders the client's requests (D59).
     */
    // TODO(#62): clients move to the database, and their DECK servers and model profiles replace externalRouting
    public record ClientConfig(
            ClientName name,
            ApiKey key,
            Priority priority,
            boolean externalRouting
    ) {
        /** The configuration's form: the key bound as text. A list entry without its key binds it as null. */
        @ConstructorBinding
        public ClientConfig(
                final ClientName name,
                final @Nullable String key,
                final Priority priority,
                final boolean externalRouting
        ) {
            this(
                    name,
                    ApiKey.fromConfiguration(key, "dealer.clients has no key for " + name),
                    priority,
                    externalRouting
            );
        }
    }

    /**
     * A DECK server. The operator classifies it as local or external (D94). DEALER holds the server's DECK key. For an
     * external server, DEALER also holds the provider credential that it forwards in v0.5 (D104). DEALER reads the
     * credential from an environment variable.
     */
    public record DeckServerConfig(
            ServerName name,
            String url,
            ServerType egress,
            ApiKey key,
            @Nullable String providerCredentialEnv
    ) {
        /** The configuration's form: the key bound as text. A list entry without its key binds it as null. */
        @ConstructorBinding
        public DeckServerConfig(
                final ServerName name,
                final String url,
                final ServerType egress,
                final @Nullable String key,
                final @Nullable String providerCredentialEnv
        ) {
            this(
                    name,
                    url,
                    egress,
                    ApiKey.fromConfiguration(key, "dealer.servers has no key for " + name),
                    providerCredentialEnv
            );
        }
    }

    /**
     * DEALER has the following timers:
     * <ul>
     * <li>{@code minLeaseSeconds} (M): how long a lease is ready before it can be evicted.</li>
     * <li>{@code idleSeconds} (N): how long a lease can be idle before it's released.</li>
     * <li>{@code readinessTimeoutSeconds}: how long a request waits for its lease to be ready.</li>
     * <li>{@code readinessPollMillis}: how often a waiting request asks DECK whether its lease is ready.</li>
     * <li>{@code tickMillis}: how often idle leases are released and the queue is dispatched.</li>
     * <li>{@code deckRefreshMillis}: how often DEALER refreshes every DECK server's model profiles.</li>
     * <li>{@code keepAliveSeconds}: how long a chat's stream may be silent before DEALER writes a keep-alive
     * comment.</li>
     * <li>{@code unreachableBackoffMillis}: after a lease call can't reach a DECK server, how long DEALER waits before
     * it asks that server for a lease again. Each further failure doubles the wait, up to
     * {@code unreachableBackoffMaxMillis} (#463).</li>
     * </ul>
     */
    public record Timers(
            int minLeaseSeconds,
            int idleSeconds,
            int readinessTimeoutSeconds,
            int readinessPollMillis,
            int tickMillis,
            int deckRefreshMillis,
            int keepAliveSeconds,
            int unreachableBackoffMillis,
            int unreachableBackoffMaxMillis
    ) {
        /** A first wait of 0 would turn the wait off, and a maximum below it would shrink the wait (D430). */
        public Timers {
            if (unreachableBackoffMillis <= 0) {
                throw new IllegalArgumentException(
                        "dealer.timers.unreachable-backoff-millis must be more than 0, not "
                                + unreachableBackoffMillis
                );
            }
            if (unreachableBackoffMaxMillis < unreachableBackoffMillis) {
                throw new IllegalArgumentException(
                        "dealer.timers.unreachable-backoff-max-millis is %s, less than unreachable-backoff-millis, %s"
                                .formatted(unreachableBackoffMaxMillis, unreachableBackoffMillis)
                );
            }
        }
    }

    /**
     * DEALER's calls to DECK: the lease and model-profile calls ({@code deck*}), and a forwarded chat request
     * ({@code chat*}, #426). Once the answer to the chat request has started, {@code chatIdleSeconds} is how long the
     * answer may send nothing before DEALER closes it. {@code chatMaxMinutes} is the longest time the chat request may
     * take, and it also bounds the wait for the answer to start. Both timeouts are longer than DECK's own timeouts. So
     * if the inference server or provider behind DECK fails, DECK reports the failure before DEALER's timeout ends the
     * chat request.
     */
    public record Timeouts(
            int deckConnectSeconds,
            int deckReadSeconds,
            int chatConnectSeconds,
            int chatIdleSeconds,
            int chatMaxMinutes
    ) {}
}
