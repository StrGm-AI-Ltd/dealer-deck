package com.strgmai.dealer.config;

import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.types.ClientName;
import com.strgmai.types.Priority;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

/** DEALER's keys come from its deployment, or from the demo's settings. Its application.yml has none (#413). */
class DealerPropertiesTest {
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

    @EnableConfigurationProperties(DealerProperties.class)
    static class DealerPropertiesBinding {}

    private static DealerProperties withClients(final ClientConfig... clientConfigs) {
        return new DealerProperties(
                "the-metrics-key",
                new Timers(10, 10, 5, 5, 500, 1000, 5),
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
                .hasMessage("dealer.metrics-key must not be blank"));
        dealerContextRunner.withPropertyValues("DEALER_METRICS_KEY=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.metrics-key must not be blank"));
    }

    /** A client with a blank key stops DEALER, for the same reason, and so does a client without a key. */
    @Test
    void aClientWithoutAKeyStopsDealer() {
        final var agentA = new String[] {
                "DEALER_METRICS_KEY=the-metrics-key",
                "dealer.clients[0].name=agent-a",
                "dealer.clients[0].priority=50"
        };
        dealerContextRunner.withPropertyValues(agentA)
                .withPropertyValues("dealer.clients[0].key= ")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.clients has no key for agent-a"));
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

    /** A client with the metrics key stops DEALER: the metrics key would act as that client's key. */
    @Test
    void aClientWithTheMetricsKeyStopsDealer() {
        final var agentAWithTheMetricsKey = new ClientConfig(
                AGENT_A.name(),
                "the-metrics-key",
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
                "DEALER_METRICS_KEY=the-metrics-key",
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
                        .hasMessage("dealer.servers has no key for boards"));
    }

    /** DEALER has no clients and no DECK servers until its deployment sets them. */
    @Test
    void byDefaultDealerHasNoClientsAndNoServers() {
        dealerContextRunner.withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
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
                    assertThat(properties.metricsKey()).isEqualTo("metrics-key");
                    assertThat(properties.clients())
                            .extracting(ClientConfig::name, ClientConfig::key)
                            .containsExactly(
                                    tuple(new ClientName("agent-a"), "key-agent-a"),
                                    tuple(new ClientName("agent-b"), "key-agent-b"),
                                    tuple(new ClientName("vip"), "key-vip")
                            );
                    assertThat(properties.servers())
                            .extracting(DeckServerConfig::key)
                            .containsExactly("deck-key-stub", "deck-key-nebius");
                    assertThat(context.getEnvironment().getProperty("server.address"))
                            .isEqualTo("127.0.0.1");
                });
    }
}
