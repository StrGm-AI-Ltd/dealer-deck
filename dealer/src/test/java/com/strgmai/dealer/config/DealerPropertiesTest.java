package com.strgmai.dealer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.types.ClientName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** DEALER's keys come from its deployment, or from the demo profile. Its application.yml has none (#413). */
class DealerPropertiesTest {
    /** The DECK servers' keys, which application.yml reads from variables. */
    private static final String[] DECK_KEYS = {
            "DECK_STUB_KEY=the-stub-key",
            "DECK_NEBIUS_KEY=the-nebius-key"
    };

    /** DEALER's configuration as it starts: its application.yml, and what a test adds. */
    private final ApplicationContextRunner dealerConfiguration = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(DealerConfiguration.class);

    @EnableConfigurationProperties(DealerProperties.class)
    static class DealerConfiguration {}

    /** An environment variable would win over what a test sets in the configuration's files. */
    @BeforeEach
    void noKeyVariableIsSet() {
        assumeTrue(
                System.getenv("DEALER_METRICS_KEY") == null
                        && System.getenv("DECK_STUB_KEY") == null
                        && System.getenv("DECK_NEBIUS_KEY") == null,
                "a key's variable is set in this test's environment"
        );
    }

    /**
     * Without its metrics key, or a DECK server's key, DEALER doesn't start. Each key's placeholder has an empty
     * default, so the key is empty without its variable. Without that default, Spring Boot would bind the placeholder's
     * own text, which is published here.
     */
    @Test
    void dealerDoesntStartWithoutItsKeys() {
        dealerConfiguration.withPropertyValues(DECK_KEYS)
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.metrics-key must not be blank"));
        dealerConfiguration.withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.servers has a blank key for stub"));
    }

    /** Set but empty, the metrics key stops DEALER: a request with an empty bearer key would match it. */
    @Test
    void anEmptyMetricsKeyStopsDealer() {
        dealerConfiguration.withPropertyValues(DECK_KEYS)
                .withPropertyValues("DEALER_METRICS_KEY=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.metrics-key must not be blank"));
    }

    /** A client with a blank key stops DEALER, for the same reason. */
    @Test
    void aClientWithABlankKeyStopsDealer() {
        dealerConfiguration.withPropertyValues(DECK_KEYS)
                .withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key",
                        "dealer.clients[0].name=agent-a",
                        "dealer.clients[0].key= ",
                        "dealer.clients[0].priority=50"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("dealer.clients has a blank key for agent-a"));
    }

    /** DEALER has no clients until its deployment sets them. */
    @Test
    void byDefaultDealerHasNoClients() {
        dealerConfiguration.withPropertyValues(DECK_KEYS)
                .withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context.getBean(DealerProperties.class).clients())
                        .isEmpty());
    }

    /** The demo profile has the quick start's keys and its three clients. */
    @Test
    void theDemoProfileHasTheQuickStartsKeysAndClients() {
        dealerConfiguration.withPropertyValues("spring.profiles.active=demo")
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
