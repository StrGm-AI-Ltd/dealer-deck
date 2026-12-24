package com.strgmai.functional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.Objects.requireNonNull;
import static org.testcontainers.postgresql.PostgreSQLContainer.POSTGRESQL_PORT;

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
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.MountableFile;

/**
 * DEALER and three DECK servers, run from their boot jars in containers on one network, and started once for all the
 * tests in the JVM:
 * <ul>
 * <li>{@code deck-stub}: the stub DECK, which simulates its models;</li>
 * <li>{@code deck-openai}: an OpenAI-compatible DECK. Its provider is WireMock, which the DECK reaches through
 * Toxiproxy;</li>
 * <li>{@code deck-local}: the LOCAL DECK, which runs models on its workers' boards. It has one board, {@code board}.
 * The board is a WireMock that plays both the board's worker program and the llama.cpp server that an instance runs
 * there;</li>
 * <li>{@code dealer}: DEALER, with the three DECK servers. DEALER reaches the OpenAI-compatible DECK through Toxiproxy
 * too, so a test can break either connection;</li>
 * <li>{@code dealer-db}: DEALER's PostgreSQL, in the image that the build pins;</li>
 * <li>{@code deck-stub-db}, {@code deck-openai-db} and {@code deck-local-db}: each DECK server's own PostgreSQL. The
 * stub ships its settings. The other servers get their settings, their profiles and the LOCAL server's worker from
 * deployment migrations. An installation gets them the same way.</li>
 * </ul>
 * When the JVM exits, Ryuk removes the containers. Ryuk is Testcontainers' reaper.
 */
final class DealerDeckStack {
    /** The Java runtime that the boot jars run on: the JDK build that the project is built with. */
    private static final String JAVA_IMAGE = "eclipse-temurin:21.0.12.1_1-jre";
    private static final String WIREMOCK_IMAGE = "wiremock/wiremock:3.13.2";
    private static final String TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.13.0";
    /** The port that each application listens on in its container. */
    private static final int APPLICATION_PORT = 8080;
    /**
     * Toxiproxy's listening ports: towards the provider, and towards the OpenAI-compatible DECK. The OpenAI-compatible
     * DECK's settings migration names the port towards the provider too.
     */
    private static final int PROVIDER_PROXY_PORT = 8666;
    private static final int DECK_OPENAI_PROXY_PORT = 8667;
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(2);
    private static final String HEAP_LIMIT = "-Xmx256m";

    /** DEALER's database: its host on the network, and the database and user that DEALER logs in with. */
    private static final String DATABASE_HOST = "dealer-db";
    private static final String DATABASE = "dealer";
    private static final String DATABASE_PASSWORD = "dealer-db-password";
    /** Each DECK server's database, and the user that it logs in with. */
    private static final String DECK_DATABASE = "deck";
    private static final String DECK_DATABASE_PASSWORD = "deck-db-password";
    /** Where the OpenAI-compatible DECK's deployment migrations are, in its container. */
    private static final String DEPLOYMENT_MIGRATIONS = "/deployment";
    /** The OpenAI-compatible DECK's deployment migrations: its settings, then its profiles. */
    private static final List<String> DEPLOYMENT_MIGRATION_FILES = List.of(
            "V1__deck_settings.sql",
            "V2__profiles.sql"
    );

    static final String DECK_STUB_KEY = "deck-key-stub-of-at-least-32-characters";
    static final String DECK_OPENAI_KEY = "deck-key-fake-of-at-least-32-characters";
    static final String DECK_LOCAL_KEY = "deck-key-boards-of-at-least-32-characters";
    /** The LOCAL DECK server's name: its profiles are {@code boards/<model>}. */
    static final String BOARDS = "boards";
    /** The key that the board's inference servers take. The LOCAL server reads the key from its engine's key file. */
    static final String INFERENCE_KEY = "the-inference-key";
    /** The board's status, as worker.yaml's example has it. */
    private static final String BOARD_STATUS = """
            {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
             "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000}, "storage": {"readBytesPerSecond": 1500000000},
             "engines": ["llama_cpp"]}""";
    /** Where the board's inference server answers, as its worker reports it: on the stand-in board itself. */
    static final String INFERENCE_SERVER_ADDRESS = "board:8080";
    /** The LOCAL DECK's deployment migrations, and its key files. */
    private static final List<String> LOCAL_DEPLOYMENT_MIGRATION_FILES = List.of(
            "V1__deck_settings.sql",
            "V2__boards.sql"
    );
    private static final String LOCAL_KEYS = "/etc/deck";
    private static final String WORKER_KEY = "the-worker-key";
    /** An instance as the board's worker program reports it: running, at the stand-in's address. */
    private static final String RUNNING_INSTANCE = """
            {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen3-8b",
             "share": 1.0, "state": "running", "address": "%s", "failure": null,
             "createdAtMs": 1796774400000}""".formatted(INFERENCE_SERVER_ADDRESS);
    static final String METRICS_KEY = "metrics-key-of-at-least-32-characters";
    /**
     * The provider credential that DEALER holds for the OpenAI-compatible DECK. The DECK forwards the credential to the
     * provider.
     */
    static final String PROVIDER_CREDENTIAL = "provider-secret";
    /**
     * The OpenAI-compatible DECK server's name, and its provider's name. The server's profiles are
     * {@code fake/<model>}.
     */
    static final String FAKE = "fake";
    /** The provider's model without a lease limit (its deployment migration's profiles). */
    static final String STREAM_MODEL = "stream";
    /** The streaming model's profile, as DEALER names it: the server's name, then the model's. */
    static final String STREAM_PROFILE = FAKE + "/" + STREAM_MODEL;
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
    private final WireMock board;
    private final Proxy providerProxy;
    private final Proxy deckOpenAiProxy;

    private DealerDeckStack(
            final GenericContainer<?> dealer,
            final GenericContainer<?> deckStub,
            final GenericContainer<?> deckOpenAi,
            final WireMock provider,
            final WireMock board,
            final Proxy providerProxy,
            final Proxy deckOpenAiProxy
    ) {
        this.dealer = dealer;
        this.deckStub = deckStub;
        this.deckOpenAi = deckOpenAi;
        this.provider = provider;
        this.board = board;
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

    /**
     * Restarts the OpenAI-compatible DECK, as a deploy or a crash would. The DECK loses the leases that it keeps in
     * memory (#103).
     */
    void restartDeckOpenAi() {
        deckOpenAi.stop();
        deckOpenAi.start();
    }

    /** The provider behind the OpenAI-compatible DECK. */
    WireMock provider() {
        return provider;
    }

    /** The LOCAL DECK's board: its worker program, and the llama.cpp server that an instance runs on the board. */
    WireMock board() {
        return board;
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
        return URI.create(
                "http://" + container.getHost() + ":" + container.getMappedPort(APPLICATION_PORT)
        );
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
        final var boardContainer = new GenericContainer<>(WIREMOCK_IMAGE)
                .withNetwork(NETWORK)
                .withNetworkAliases("board")
                .withExposedPorts(APPLICATION_PORT)
                .waitingFor(Wait.forHttp("/__admin/mappings").forStatusCode(200));
        final var deckStubDatabase = deckDatabase("deck-stub-db");
        final var deckOpenAiDatabase = deckDatabase("deck-openai-db");
        final var deckLocalDatabase = deckDatabase("deck-local-db");
        Startables.deepStart(
                wiremock,
                boardContainer,
                toxiproxy,
                database,
                deckStubDatabase,
                deckOpenAiDatabase,
                deckLocalDatabase
        )
                .join();
        final var board = new WireMock(
                boardContainer.getHost(),
                boardContainer.getMappedPort(APPLICATION_PORT)
        );
        theBoardRunsWhatItsAskedTo(board);
        final var toxiproxyClient = new ToxiproxyClient(
                toxiproxy.getHost(),
                toxiproxy.getControlPort()
        );
        final Proxy providerProxy;
        final Proxy deckOpenAiProxy;
        try {
            providerProxy = toxiproxyClient.createProxy(
                    "provider",
                    "0.0.0.0:" + PROVIDER_PROXY_PORT,
                    "wiremock:" + APPLICATION_PORT
            );
            deckOpenAiProxy = toxiproxyClient.createProxy(
                    "deck-openai",
                    "0.0.0.0:" + DECK_OPENAI_PROXY_PORT,
                    "deck-openai:" + APPLICATION_PORT
            );
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        final var deckStub = withDatabase(
                application(
                        "deck-stub",
                        List.of("--deck.time-factor=1", "--deck.api-key=" + DECK_STUB_KEY)
                ),
                "deck-stub-db"
        );
        final var deckOpenAi = application(
                "deck-openai",
                List.of("--deck.server-name=" + FAKE, "--deck.api-key=" + DECK_OPENAI_KEY)
        );
        withDatabase(deckOpenAi, "deck-openai-db")
                .withEnv("DECK_DEPLOYMENTMIGRATIONS_LOCATIONS", "filesystem:" + DEPLOYMENT_MIGRATIONS);
        DEPLOYMENT_MIGRATION_FILES.forEach(migration -> deckOpenAi.withCopyFileToContainer(
                MountableFile.forClasspathResource("deck-openai-deployment/" + migration), DEPLOYMENT_MIGRATIONS + "/" + migration));
        final var deckLocal = application(
                "deck-local",
                List.of(
                        "--deck.server-name=" + BOARDS,
                        "--deck.api-key=" + DECK_LOCAL_KEY,
                        "--deck.local.readiness-interval=200ms",
                        // the tests' stand-in board always reports the one instance that it was asked to run
                        "--deck.local.reconcile-interval=1h"
                )
        );
        final var deploymentMigrations = "filesystem:" + DEPLOYMENT_MIGRATIONS;
        withDatabase(deckLocal, "deck-local-db")
                .withEnv("DECK_DEPLOYMENTMIGRATIONS_LOCATIONS", deploymentMigrations)
                .withCopyToContainer(Transferable.of(WORKER_KEY), LOCAL_KEYS + "/board-1.key")
                .withCopyToContainer(
                        Transferable.of(INFERENCE_KEY),
                        LOCAL_KEYS + "/board-1-inference.key"
                );
        LOCAL_DEPLOYMENT_MIGRATION_FILES.forEach(migration -> deckLocal.withCopyFileToContainer(
                MountableFile.forClasspathResource("deck-local-deployment/" + migration),
                DEPLOYMENT_MIGRATIONS + "/" + migration
        ));
        Startables.deepStart(deckStub, deckOpenAi, deckLocal).join();
        final var dealer = application("dealer", List.of(
                        "--dealer.timers.min-lease-seconds=1",
                        "--dealer.timers.idle-seconds=" + IDLE_TIMEOUT.toSeconds(),
                        "--dealer.timers.keep-alive-seconds=" + KEEP_ALIVE_INTERVAL.toSeconds()))
                // no key has a default (#413): the stack sets each one that it uses
                .withEnv("DEALER_METRICS_KEY", METRICS_KEY)
                .withEnv("DEALER_CLIENTS_0_NAME", Chats.AGENT_A)
                .withEnv("DEALER_CLIENTS_0_KEY", Chats.AGENT_A_KEY)
                .withEnv("DEALER_CLIENTS_0_PRIORITY", String.valueOf(Chats.AGENT_A_PRIORITY))
                .withEnv("DEALER_CLIENTS_0_EXTERNALROUTING", "true")
                .withEnv("DEALER_CLIENTS_1_NAME", Chats.VIP)
                .withEnv("DEALER_CLIENTS_1_KEY", Chats.VIP_KEY)
                .withEnv("DEALER_CLIENTS_1_PRIORITY", String.valueOf(Chats.VIP_PRIORITY))
                .withEnv("DEALER_CLIENTS_1_EXTERNALROUTING", "false")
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
                .withEnv("DEALER_SERVERS_2_NAME", BOARDS)
                .withEnv("DEALER_SERVERS_2_URL", "http://deck-local:" + APPLICATION_PORT)
                .withEnv("DEALER_SERVERS_2_EGRESS", "local")
                .withEnv("DEALER_SERVERS_2_KEY", DECK_LOCAL_KEY)
                .withEnv(
                        "DEALER_DB_URL",
                        "jdbc:postgresql://" + DATABASE_HOST + ":" + POSTGRESQL_PORT
                                + "/" + DATABASE
                )
                .withEnv("DEALER_DB_USERNAME", DATABASE)
                .withEnv("DEALER_DB_PASSWORD", DATABASE_PASSWORD);
        dealer.start();
        final var provider = new WireMock(
                wiremock.getHost(),
                wiremock.getMappedPort(APPLICATION_PORT)
        );
        return new DealerDeckStack(
                dealer,
                deckStub,
                deckOpenAi,
                provider,
                board,
                providerProxy,
                deckOpenAiProxy
        );
    }

    /**
     * The board's worker program, which answers as worker.yaml says. At first, it runs nothing. When asked, it starts
     * an instance and reports the instance running at once, at {@link #INFERENCE_SERVER_ADDRESS}. A test stubs the
     * instance's chats.
     */
    private static void theBoardRunsWhatItsAskedTo(final WireMock board) {
        board.register(get(urlEqualTo("/instances")).willReturn(okJson("{\"instances\": []}")));
        // the board's real free memory, which DECK reads before it starts anything there (D411): about 14.6 GiB
        board.register(get(urlEqualTo("/status")).willReturn(okJson(BOARD_STATUS)));
        // the deployment's profile's model, whose files the board holds (D419)
        board.register(get(urlEqualTo("/models")).willReturn(okJson(
                "{\"models\": [{\"name\": \"qwen3-8b\", \"fileState\": \"present\"}]}"
        )));
        board.register(put(urlPathMatching("/instances/[0-9a-f-]+")).willReturn(aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/json")
                .withBody(
                        RUNNING_INSTANCE.replace("\"running\"", "\"starting\"")
                                .replace("\"" + INFERENCE_SERVER_ADDRESS + "\"", "null")
                )));
        board.register(
                get(urlPathMatching("/instances/[0-9a-f-]+")).willReturn(okJson(RUNNING_INSTANCE))
        );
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
        return deck.withEnv(
                "DECK_DB_URL",
                "jdbc:postgresql://" + databaseHost + ":" + POSTGRESQL_PORT + "/" + DECK_DATABASE
        )
                .withEnv("DECK_DB_USERNAME", DECK_DATABASE)
                .withEnv("DECK_DB_PASSWORD", DECK_DATABASE_PASSWORD);
    }

    /** A boot jar in the Java runtime's image, with its configuration as command-line arguments. */
    private static GenericContainer<?> application(
            final String application,
            final List<String> arguments
    ) {
        final var command = Stream.concat(
                Stream.of(
                        "java",
                        HEAP_LIMIT,
                        "-jar",
                        "/app.jar",
                        "--server.port=" + APPLICATION_PORT
                ),
                arguments.stream()
        )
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

    private static String postgresImage() {
        return requireNonNull(System.getProperty("functional.postgres-image"),
                "Run the functional tests through Gradle (./gradlew functionalTest), which pins DEALER's PostgreSQL image");
    }

    private static Path bootJar(final String application) {
        return Path.of(requireNonNull(System.getProperty("functional.jar." + application),
                "Run the functional tests through Gradle (./gradlew functionalTest), which builds the boot jars"));
    }
}
