package com.strgmai.dealer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.types.ClientName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

/** DEALER's keys come from its deployment, or from the demo profile. Its application.yml has none (#413). */
class DealerPropertiesTest {
    /** The variables that application.yml reads the DECK servers' keys from, each set to a key. */
    private static final String[] DECK_KEY_VARIABLES = {
            "DECK_STUB_KEY=the-stub-key",
            "DECK_NEBIUS_KEY=the-nebius-key"
    };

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

    /**
     * Without its metrics key, or a DECK server's key, DEALER doesn't start. Each key's placeholder has an empty
     * default, so the key is empty without its variable. Without that default, Spring Boot would bind the
     * placeholder's own text, which is published here.
     */
    @Test
    void dealerDoesntStartWithoutItsKeys() {
        dealerContextRunner.withPropertyValues(DECK_KEY_VARIABLES)
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.metrics-key must not be blank"));
        dealerContextRunner.withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.servers has no key for stub"));
        dealerContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key",
                        "DECK_STUB_KEY=the-stub-key"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.servers has no key for nebius"));
    }

    /** Set but empty, the metrics key stops DEALER: a request with an empty bearer key would match it. */
    @Test
    void anEmptyMetricsKeyStopsDealer() {
        dealerContextRunner.withPropertyValues(DECK_KEY_VARIABLES)
                .withPropertyValues("DEALER_METRICS_KEY=")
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
        dealerContextRunner.withPropertyValues(DECK_KEY_VARIABLES)
                .withPropertyValues(agentA)
                .withPropertyValues("dealer.clients[0].key= ")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.clients has no key for agent-a"));
        dealerContextRunner.withPropertyValues(DECK_KEY_VARIABLES)
                .withPropertyValues(agentA)
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.clients has no key for agent-a"));
    }

    /**
     * A DECK server set without its key stops DEALER. For example, a deployment sets its servers through the
     * environment, and leaves out one server's key variable.
     */
    @Test
    void aDeckServerWithoutAKeyStopsDealer() {
        dealerContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key",
                        "dealer.servers[0].name=boards",
                        "dealer.servers[0].url=http://deck-local:8084",
                        "dealer.servers[0].egress=local"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.servers has no key for boards"));
    }

    /** DEALER has no clients until its deployment sets them. */
    @Test
    void byDefaultDealerHasNoClients() {
        dealerContextRunner.withPropertyValues(DECK_KEY_VARIABLES)
                .withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context.getBean(DealerProperties.class).clients())
                        .isEmpty());
    }

    /** The demo profile has the quick start's keys and its three clients. */
    @Test
    void theDemoProfileHasTheQuickStartsKeysAndClients() {
        dealerContextRunner.withPropertyValues("spring.profiles.active=demo")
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
                });
    }
}
