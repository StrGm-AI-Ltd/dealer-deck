package com.strgmai.dealer.config;

import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ClientName;
import com.strgmai.types.Priority;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.StandardEnvironment;

/** DEALER's keys come from its deployment, or from the demo's settings. Its application.yml has none (#413). */
class DealerPropertiesTest {
    /** What {@link ApiKey} says of an empty or short key. */
    private static final String SHORT_KEY_MESSAGE =
            "An API key needs at least 32 characters, for example from `openssl rand -hex 32`";

    /** What {@link ApiKey} says of a key that a header can't carry (#599). */
    private static final String UNSENDABLE_KEY_MESSAGE =
            "An API key may hold only visible ASCII characters, from ! to ~, with no space, tab or line break";

    /**
     * DEALER's configuration as it starts: its application.yml, and what a test adds. The machine's environment is
     * left out, so a key variable exported there can't change a test's result.
     */
    private final ApplicationContextRunner dealerContextRunner = new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment()
                    .getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(DealerPropertiesBinding.class);

    /** The variable that application.yml reads the metrics key from, set to a key of the tests. */
    private static final String METRICS_KEY_SETTING =
            "DEALER_METRICS_KEY=the-metrics-key-of-at-least-32-characters";

    /** One of the demo's keys in demo/dealer.yml, which are all named the same way. */
    private static ApiKey demoKey(final String holder) {
        return new ApiKey("demo-" + holder + "-key-published-in-this-repository");
    }

    @EnableConfigurationProperties(DealerProperties.class)
    static class DealerPropertiesBinding {}

    private static DealerProperties withClients(final ClientConfig... clientConfigs) {
        return new DealerProperties(
                new ApiKey("the-metrics-key-of-at-least-32-characters"),
                new Timers(10, 10, 5, 5, 500, 1000, 5, 1000, 30000, 86400),
                new Timeouts(5, 10, 5, 300, 5),
                10,
                List.of(clientConfigs),
                List.of()
        );
    }

    /**
     * Without its metrics key, DEALER doesn't start. The key's placeholder has an empty default, so the key is empty
     * without its variable. Without that default, Spring Boot would bind the placeholder's own text, which is
     * published here. Set but empty, the key stops DEALER too: a request with an empty bearer key would match it.
     */
    @Test
    void dealerDoesntStartWithoutItsMetricsKey() {
        dealerContextRunner.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage(SHORT_KEY_MESSAGE));
        dealerContextRunner.withPropertyValues("DEALER_METRICS_KEY=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(SHORT_KEY_MESSAGE));
    }

    /** A client with a blank key stops DEALER, for the same reason, and so does a client without a key. */
    @Test
    void aClientWithoutAKeyStopsDealer() {
        final var agentA = new String[] {
                METRICS_KEY_SETTING,
                "dealer.clients[0].name=agent-a",
                "dealer.clients[0].priority=50"
        };
        dealerContextRunner.withPropertyValues(agentA)
                .withPropertyValues("dealer.clients[0].key= ")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(SHORT_KEY_MESSAGE));
        dealerContextRunner.withPropertyValues(agentA)
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.clients has no key for agent-a"));
    }

    /**
     * A request is served as the first client with its key, so two clients with one key stop DEALER. Otherwise, a
     * mistake in the configuration could serve a client that must stay local as one that may use external servers.
     */
    @Test
    void twoClientsWithOneKeyStopDealer() {
        final var vipWithAgentAsKey = new ClientConfig(
                new ClientName("vip"),
                AGENT_A.key(),
                new Priority(80),
                false
        );
        assertThatThrownBy(() -> withClients(AGENT_A, vipWithAgentAsKey))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dealer.clients gives agent-a and vip the same key");
    }

    /**
     * Two clients with one name would share sessions, since DEALER keys a session by its client's name (#564). Names
     * that differ only in case are one name in the domain model (D306), so they stop DEALER too.
     */
    @Test
    void twoClientsWithOneNameStopDealer() {
        List.of("agent-a", "Agent-A").forEach(secondName -> {
            final var agentAWithAnotherKey = new ClientConfig(
                    new ClientName(secondName),
                    new ApiKey("another-agent-a-key-of-at-least-32-characters"),
                    new Priority(80),
                    true
            );
            assertThatThrownBy(() -> withClients(AGENT_A, agentAWithAnotherKey))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(
                            "dealer.clients gives agent-a and " + secondName
                                    + " one name: each client needs its own, even when case is ignored"
                    );
        });
    }

    /** A client with the metrics key stops DEALER: the metrics key would act as that client's key. */
    @Test
    void aClientWithTheMetricsKeyStopsDealer() {
        final var agentAWithTheMetricsKey = new ClientConfig(
                AGENT_A.name(),
                new ApiKey("the-metrics-key-of-at-least-32-characters"),
                AGENT_A.priority(),
                AGENT_A.externalRouting()
        );
        assertThatThrownBy(() -> withClients(agentAWithTheMetricsKey))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dealer.clients gives agent-a the metrics key");
    }

    /**
     * A DECK server set without its key stops DEALER. For example, a deployment sets its servers through the
     * environment, and leaves out one server's key variable. A blank key stops DEALER too.
     */
    @Test
    void aDeckServerWithoutAKeyStopsDealer() {
        final var boards = new String[] {
                METRICS_KEY_SETTING,
                "dealer.servers[0].name=boards",
                "dealer.servers[0].url=http://deck-local:8084",
                "dealer.servers[0].egress=local"
        };
        dealerContextRunner.withPropertyValues(boards)
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.servers has no key for boards"));
        dealerContextRunner.withPropertyValues(boards)
                .withPropertyValues("dealer.servers[0].key= ")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(SHORT_KEY_MESSAGE));
    }

    /**
     * DEALER finds a server by its name, so two servers with one name stop DEALER, even when their cases differ (#562).
     */
    @Test
    void twoDeckServersWithOneNameStopDealer() {
        List.of("boards", "Boards").forEach(secondName -> dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.servers[0].name=boards",
                        "dealer.servers[0].url=http://deck-local:8084",
                        "dealer.servers[0].egress=local",
                        "dealer.servers[0].key=the-boards-key-of-at-least-32-characters",
                        "dealer.servers[1].name=" + secondName,
                        "dealer.servers[1].url=http://deck-other:8084",
                        "dealer.servers[1].egress=local",
                        "dealer.servers[1].key=the-other-key-of-at-least-32-characters"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(
                                "dealer.servers gives boards and " + secondName
                                        + " one name: each server needs its own, even when case is ignored"
                        )));
    }

    /**
     * A DECK server's name goes unchanged into DEALER's headers and comment. So a name in another form stops DEALER
     * (D432).
     */
    @Test
    void aDeckServerNameInAnotherFormStopsDealer() {
        dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.servers[0].name=the boards",
                        "dealer.servers[0].url=http://deck-local:8084",
                        "dealer.servers[0].egress=local",
                        "dealer.servers[0].key=the-boards-key-of-at-least-32-characters"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .hasStackTraceContaining(
                                "Failed to bind properties under 'dealer.servers[0].name'"
                        )
                        .rootCause()
                        .hasMessageStartingWith(
                                "A DECK server's name must have 1 to 128 characters"
                        ));
    }

    /**
     * After a lease call that can't connect, a first wait of 0 would turn the wait off. A maximum below the first wait
     * would shrink it. Either stops DEALER at startup, with a message that names the key (D430).
     */
    @Test
    void aWaitThatCantGrowStopsDealer() {
        dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.timers.unreachable-backoff-millis=0"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(
                                "dealer.timers.unreachable-backoff-millis must be more than 0, not 0"
                        ));
        dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.timers.unreachable-backoff-max-millis=500"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(
                                "dealer.timers.unreachable-backoff-max-millis is 500, less than "
                                        + "unreachable-backoff-millis, 1000"
                        ));
    }

    /**
     * A session idle time that isn't longer than the lease idle time stops DEALER. So does 0, which is what a misspelt
     * key leaves: my inference from the lenient binding (#485). The default is the domain model's 24 hours (#606).
     */
    @Test
    void aSessionIdleTimeNoLongerThanTheLeaseIdleTimeStopsDealer() {
        final var refusal = "dealer.timers.session-idle-seconds is %s, but it must be longer than "
                + "idle-seconds, 10";
        List.of(10, 0).forEach(sessionIdleSeconds -> dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.timers.session-idle-seconds=" + sessionIdleSeconds
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(refusal.formatted(sessionIdleSeconds))));
        dealerContextRunner.withPropertyValues(
                        METRICS_KEY_SETTING,
                        "dealer.timers.session-idle-seconds=11"
                )
                .run(context -> assertThat(sessionIdleSeconds(context)).isEqualTo(11));
        dealerContextRunner.withPropertyValues(METRICS_KEY_SETTING)
                .run(context -> assertThat(sessionIdleSeconds(context)).isEqualTo(86400));
    }

    private static int sessionIdleSeconds(final ApplicationContext context) {
        return context.getBean(DealerProperties.class).timers().sessionIdleSeconds();
    }

    /** DEALER has no clients and no DECK servers until its deployment sets them. */
    @Test
    void byDefaultDealerHasNoClientsAndNoServers() {
        dealerContextRunner.withPropertyValues(METRICS_KEY_SETTING)
                .run(context -> {
                    final var properties = context.getBean(DealerProperties.class);
                    assertThat(properties.clients()).isEmpty();
                    assertThat(properties.servers()).isEmpty();
                });
    }

    /** The demo's settings, outside the jar, have the quick start's keys, clients and servers, on this computer. */
    @Test
    void theDemoHasTheQuickStartsKeysAndClients() {
        dealerContextRunner.withPropertyValues(
                        "spring.config.additional-location=file:../demo/dealer.yml"
                )
                .run(context -> {
                    final var properties = context.getBean(DealerProperties.class);
                    assertThat(properties.metricsKey()).isEqualTo(demoKey("metrics"));
                    assertThat(properties.clients())
                            .extracting(ClientConfig::name, ClientConfig::key)
                            .containsExactly(
                                    tuple(new ClientName("agent-a"), demoKey("agent-a")),
                                    tuple(new ClientName("agent-b"), demoKey("agent-b")),
                                    tuple(new ClientName("vip"), demoKey("vip"))
                            );
                    assertThat(properties.servers())
                            .extracting(DeckServerConfig::key)
                            .containsExactly(demoKey("deck-stub"), demoKey("deck-nebius"));
                    assertThat(context.getEnvironment().getProperty("server.address"))
                            .isEqualTo("127.0.0.1");
                });
    }

    /** A real key, only shorter than the rule allows: a deployment that upgrades could hold one. */
    private static final String SHORT_REAL_KEY = "a-real-but-short-key-123";

    /** A start of DEALER's configuration alone, as DEALER starts it, without the machine's environment. */
    private static void start(final String... arguments) {
        final var application = new SpringApplication(DealerPropertiesBinding.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        final var environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);
        application.run(arguments);
    }

    /**
     * A short key stops DEALER's start, whether it's the metrics key, a client's or a DECK server's. Spring Boot's
     * report of the failed start never prints it (#534).
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aShortKeyStopsTheStartWithoutBeingPrinted(final CapturedOutput output) {
        final var aLongKey = "--dealer.metrics-key=the-metrics-key-of-at-least-32-characters";
        final var shortKeys = List.of(
                List.of(
                        "--dealer.metrics-key=" + SHORT_REAL_KEY,
                        "--dealer.clients=",
                        "--dealer.servers="
                ),
                List.of(
                        aLongKey,
                        "--dealer.clients[0].name=agent-a",
                        "--dealer.clients[0].key=" + SHORT_REAL_KEY,
                        "--dealer.clients[0].priority=50",
                        "--dealer.servers="
                ),
                List.of(
                        aLongKey,
                        "--dealer.clients=",
                        "--dealer.servers[0].name=boards",
                        "--dealer.servers[0].url=http://deck-local:8084",
                        "--dealer.servers[0].egress=local",
                        "--dealer.servers[0].key=" + SHORT_REAL_KEY
                )
        );
        shortKeys.forEach(arguments -> {
            final var argumentArray = arguments.toArray(String[]::new);
            assertThatThrownBy(() -> start(argumentArray))
                    .as(arguments.toString())
                    .hasRootCauseMessage(SHORT_KEY_MESSAGE);
        });
        assertThat(output.toString())
                .contains("APPLICATION FAILED TO START")
                .doesNotContain(SHORT_REAL_KEY);
    }

    /** A key that a header can't carry stops DEALER's start, and the report never prints it (#599). */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aKeyWithALineBreakStopsTheStartWithoutBeingPrinted(final CapturedOutput output) {
        final var keyWithALineBreak = "the-metrics-key-of-at-least-32-characters\n";
        assertThatThrownBy(() -> start(
                "--dealer.metrics-key=" + keyWithALineBreak,
                "--dealer.clients=",
                "--dealer.servers="
        ))
                .hasRootCauseMessage(UNSENDABLE_KEY_MESSAGE);
        assertThat(output.toString())
                .contains("APPLICATION FAILED TO START")
                .doesNotContain(keyWithALineBreak.strip());
    }

    /** A configuration without the metrics key at all, for example one that replaces the jar's application.yml. */
    @Test
    void aMissingMetricsKeyStopsTheStart() {
        final var noApplicationYml =
                "--spring.config.location=optional:classpath:/no-configuration/";
        assertThatThrownBy(() -> start(noApplicationYml, "--dealer.clients=", "--dealer.servers="))
                .hasRootCauseMessage("dealer.metrics-key is missing");
    }
}
