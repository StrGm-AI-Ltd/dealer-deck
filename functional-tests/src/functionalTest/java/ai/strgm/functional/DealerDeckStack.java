package ai.strgm.functional;

import static java.util.Objects.requireNonNull;

import com.github.tomakehurst.wiremock.client.WireMock;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.MountableFile;

/**
 * DEALER and two DECK servers, run from their boot jars in containers on one network, and started once for all the
 * tests in the JVM:
 * <ul>
 * <li>{@code deck-stub}: the stub DECK, which simulates its models;</li>
 * <li>{@code deck-openai}: an OpenAI-compatible DECK, whose provider is WireMock, reached through Toxiproxy;</li>
 * <li>{@code dealer}: DEALER, with both DECK servers. It reaches the OpenAI-compatible one through Toxiproxy too, so a
 * test can break either connection;</li>
 * <li>{@code dealer-db}: DEALER's PostgreSQL, in the image the build pins;</li>
 * <li>{@code deck-stub-db} and {@code deck-openai-db}: each DECK server's own PostgreSQL. The stub ships its settings;
 * the OpenAI-compatible DECK gets its own from a deployment migration, as an installation does.</li>
 * </ul>
 * Ryuk, Testcontainers' reaper, removes the containers when the JVM exits.
 */
final class DealerDeckStack {
    /** The Java runtime the boot jars run on: the JDK build the project is built with. */
    private static final String JAVA_IMAGE = "eclipse-temurin:21.0.12.1_1-jre";
    private static final String WIREMOCK_IMAGE = "wiremock/wiremock:3.13.2";
    private static final String TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.13.0";
    /** The port each application listens on in its container. */
    private static final int APPLICATION_PORT = 8080;
    /** Toxiproxy's listening ports: towards the provider, and towards the OpenAI-compatible DECK. */
    private static final int PROVIDER_PROXY_PORT = 8666;
    private static final int DECK_OPENAI_PROXY_PORT = 8667;
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(2);
    private static final String HEAP_LIMIT = "-Xmx256m";

    /** DEALER's database: its host on the network, and the database and user DEALER logs in with. */
    private static final String DATABASE_HOST = "dealer-db";
    private static final String DATABASE = "dealer";
    private static final String DATABASE_PASSWORD = "dealer-db-password";
    /** Each DECK server's database, and the user it logs in with. */
    private static final String DECK_DATABASE = "deck";
    private static final String DECK_DATABASE_PASSWORD = "deck-db-password";
    /** Where the OpenAI-compatible DECK's deployment migrations are, in its container. */
    private static final String DEPLOYMENT_MIGRATIONS = "/deployment";
    private static final String DEPLOYMENT_SETTINGS = "deck-openai-deployment/V1__deck_settings.sql";

    static final String DECK_STUB_KEY = "deck-key-stub";
    static final String DECK_OPENAI_KEY = "deck-key-fake";
    static final String METRICS_KEY = "metrics-key";
    /** The provider credential DEALER holds for the OpenAI-compatible DECK, which forwards it to the provider. */
    static final String PROVIDER_CREDENTIAL = "provider-secret";
    /** The OpenAI-compatible DECK server's name, and its provider's: its profiles are {@code fake/<model>}. */
    static final String FAKE = "fake";
    /** The provider's model without a lease limit. */
    static final String STREAM_MODEL = "stream";
    /** The provider's model with a budget of one lease, so a second session's request needs an eviction. */
    static final String SINGLE_LEASE_MODEL = "single";
    /** DEALER's timers, short so the tests are quick. */
    static final Duration IDLE_TIMEOUT = Duration.ofSeconds(3);
    static final Duration KEEP_ALIVE_INTERVAL = Duration.ofSeconds(1);

    private static final Network NETWORK = Network.newNetwork();

    private final GenericContainer<?> dealer;
    private final GenericContainer<?> deckStub;
    private final GenericContainer<?> deckOpenAi;
    private final WireMock provider;
    private final Proxy providerProxy;
    private final Proxy deckOpenAiProxy;

    private DealerDeckStack(
            final GenericContainer<?> dealer,
            final GenericContainer<?> deckStub,
            final GenericContainer<?> deckOpenAi,
            final WireMock provider,
            final Proxy providerProxy,
            final Proxy deckOpenAiProxy
    ) {
        this.dealer = dealer;
        this.deckStub = deckStub;
        this.deckOpenAi = deckOpenAi;
        this.provider = provider;
        this.providerProxy = providerProxy;
        this.deckOpenAiProxy = deckOpenAiProxy;
    }

    /** The stack, started on first use. */
    static DealerDeckStack stack() {
        return Holder.STACK;
    }

    URI dealer() {
        return baseUri(dealer);
    }

    URI deckStub() {
        return baseUri(deckStub);
    }

    URI deckOpenAi() {
        return baseUri(deckOpenAi);
    }

    /** Restarts the OpenAI-compatible DECK, which loses the leases it keeps in memory (#103), as a deploy or a crash would. */
    void restartDeckOpenAi() {
        deckOpenAi.stop();
        deckOpenAi.start();
    }

    /** The provider behind the OpenAI-compatible DECK. */
    WireMock provider() {
        return provider;
    }

    /** The connection from the OpenAI-compatible DECK to its provider. */
    Proxy providerProxy() {
        return providerProxy;
    }

    /** The connection from DEALER to the OpenAI-compatible DECK. */
    Proxy deckOpenAiProxy() {
        return deckOpenAiProxy;
    }

    private static URI baseUri(final GenericContainer<?> container) {
        return URI.create("http://" + container.getHost() + ":" + container.getMappedPort(APPLICATION_PORT));
    }

    private static final class Holder {
        private static final DealerDeckStack STACK = start();
    }

    private static DealerDeckStack start() {
        final var wiremock = new GenericContainer<>(WIREMOCK_IMAGE)
                .withNetwork(NETWORK)
                .withNetworkAliases("wiremock")
                .withExposedPorts(APPLICATION_PORT)
                .waitingFor(Wait.forHttp("/__admin/mappings").forStatusCode(200));
        final var toxiproxy = new ToxiproxyContainer(TOXIPROXY_IMAGE)
                .withNetwork(NETWORK)
                .withNetworkAliases("toxiproxy");
        final var database = new PostgreSQLContainer(postgresImage())
                .withNetwork(NETWORK)
                .withNetworkAliases(DATABASE_HOST)
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(DATABASE_PASSWORD);
        final var deckStubDatabase = deckDatabase("deck-stub-db");
        final var deckOpenAiDatabase = deckDatabase("deck-openai-db");
        Startables.deepStart(wiremock, toxiproxy, database, deckStubDatabase, deckOpenAiDatabase).join();
        final var toxiproxyClient = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort());
        final Proxy providerProxy;
        final Proxy deckOpenAiProxy;
        try {
            providerProxy = toxiproxyClient.createProxy("provider", "0.0.0.0:" + PROVIDER_PROXY_PORT, "wiremock:" + APPLICATION_PORT);
            deckOpenAiProxy = toxiproxyClient.createProxy("deck-openai", "0.0.0.0:" + DECK_OPENAI_PROXY_PORT, "deck-openai:" + APPLICATION_PORT);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        final var deckStub = withDatabase(application("deck-stub", List.of("--deck.time-factor=1")), "deck-stub-db");
        final var deckOpenAi = application("deck-openai", Stream.concat(Stream.of(
                        "--deck.server-name=" + FAKE,
                        "--deck.api-key=" + DECK_OPENAI_KEY,
                        "--deck.upstream.provider=" + FAKE,
                        "--deck.upstream.implementation=local",
                        "--deck.upstream.base-url=http://toxiproxy:" + PROVIDER_PROXY_PORT + "/v1/"),
                Stream.of(upstreamModel(0, STREAM_MODEL, null), upstreamModel(1, SINGLE_LEASE_MODEL, 1)).flatMap(List::stream)).toList());
        withDatabase(deckOpenAi, "deck-openai-db")
                .withCopyFileToContainer(MountableFile.forClasspathResource(DEPLOYMENT_SETTINGS), DEPLOYMENT_MIGRATIONS + "/V1__deck_settings.sql")
                .withEnv("DECK_DEPLOYMENTMIGRATIONS_LOCATIONS", "filesystem:" + DEPLOYMENT_MIGRATIONS);
        Startables.deepStart(deckStub, deckOpenAi).join();
        final var dealer = application("dealer", List.of(
                        "--dealer.timers.min-lease-seconds=1",
                        "--dealer.timers.idle-seconds=" + IDLE_TIMEOUT.toSeconds(),
                        "--dealer.timers.keep-alive-seconds=" + KEEP_ALIVE_INTERVAL.toSeconds()))
                .withEnv("DEALER_SERVERS_0_NAME", "stub")
                .withEnv("DEALER_SERVERS_0_URL", "http://deck-stub:" + APPLICATION_PORT)
                .withEnv("DEALER_SERVERS_0_EGRESS", "local")
                .withEnv("DEALER_SERVERS_0_KEY", DECK_STUB_KEY)
                .withEnv("DEALER_SERVERS_1_NAME", FAKE)
                .withEnv("DEALER_SERVERS_1_URL", "http://toxiproxy:" + DECK_OPENAI_PROXY_PORT)
                .withEnv("DEALER_SERVERS_1_EGRESS", "local")
                .withEnv("DEALER_SERVERS_1_KEY", DECK_OPENAI_KEY)
                .withEnv("DEALER_SERVERS_1_PROVIDERCREDENTIALENV", "FAKE_PROVIDER_KEY")
                .withEnv("FAKE_PROVIDER_KEY", PROVIDER_CREDENTIAL)
                .withEnv("DEALER_DB_URL", "jdbc:postgresql://" + DATABASE_HOST + ":" + PostgreSQLContainer.POSTGRESQL_PORT + "/" + DATABASE)
                .withEnv("DEALER_DB_USERNAME", DATABASE)
                .withEnv("DEALER_DB_PASSWORD", DATABASE_PASSWORD);
        dealer.start();
        final var provider = new WireMock(wiremock.getHost(), wiremock.getMappedPort(APPLICATION_PORT));
        return new DealerDeckStack(dealer, deckStub, deckOpenAi, provider, providerProxy, deckOpenAiProxy);
    }

    /** A DECK server's own PostgreSQL, on the network under {@code alias}. */
    private static PostgreSQLContainer deckDatabase(final String alias) {
        return new PostgreSQLContainer(postgresImage())
                .withNetwork(NETWORK)
                .withNetworkAliases(alias)
                .withDatabaseName(DECK_DATABASE)
                .withUsername(DECK_DATABASE)
                .withPassword(DECK_DATABASE_PASSWORD);
    }

    /** A DECK server's container, logging in to its own database on the network. */
    private static GenericContainer<?> withDatabase(
            final GenericContainer<?> deck,
            final String databaseHost
    ) {
        return deck.withEnv("DECK_DB_URL", "jdbc:postgresql://" + databaseHost + ":" + PostgreSQLContainer.POSTGRESQL_PORT + "/" + DECK_DATABASE)
                .withEnv("DECK_DB_USERNAME", DECK_DATABASE)
                .withEnv("DECK_DB_PASSWORD", DECK_DATABASE_PASSWORD);
    }

    /** A boot jar in the Java runtime's image, with its configuration as command-line arguments. */
    private static GenericContainer<?> application(
            final String application,
            final List<String> arguments
    ) {
        final var command = Stream.concat(Stream.of("java", HEAP_LIMIT, "-jar", "/app.jar", "--server.port=" + APPLICATION_PORT), arguments.stream())
                .toArray(String[]::new);
        return new GenericContainer<>(JAVA_IMAGE)
                .withNetwork(NETWORK)
                .withNetworkAliases(application)
                .withCopyFileToContainer(MountableFile.forHostPath(bootJar(application)), "/app.jar")
                .withCommand(command)
                .withExposedPorts(APPLICATION_PORT)
                // each application's log goes to the test's log, under the application's name
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger(application)))
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200).withStartupTimeout(STARTUP_TIMEOUT));
    }

    /** The OpenAI-compatible DECK's configuration of one of its provider's models. */
    private static List<String> upstreamModel(
            final int index,
            final String model,
            final @Nullable Integer maxLeases
    ) {
        final var prefix = "--deck.upstream.models[" + index + "].";
        final var settings = Stream.of(
                prefix + "model=" + model,
                prefix + "context-window=65536",
                prefix + "input-per-m-tok=0.1",
                prefix + "cached-input-per-m-tok=0.05",
                prefix + "output-per-m-tok=0.3");
        return Stream.concat(settings, maxLeases == null ? Stream.empty() : Stream.of(prefix + "max-leases=" + maxLeases)).toList();
    }

    private static String postgresImage() {
        return requireNonNull(System.getProperty("functional.postgres-image"),
                "Run the functional tests through Gradle (./gradlew functionalTest), which pins DEALER's PostgreSQL image");
    }

    private static Path bootJar(final String application) {
        return Path.of(requireNonNull(System.getProperty("functional.jar." + application),
                "Run the functional tests through Gradle (./gradlew functionalTest), which builds the boot jars"));
    }
}
