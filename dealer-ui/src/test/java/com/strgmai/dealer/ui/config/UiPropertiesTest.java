package com.strgmai.dealer.ui.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.strgmai.dealer.ui.config.UiProperties.Endpoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The keys that the UI sends come from its deployment, or from the demo profile. Its application.yml has none
 * (#413).
 */
class UiPropertiesTest {
    /** The UI's configuration as it starts: its application.yml, and what a test adds. */
    private final ApplicationContextRunner uiConfiguration = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(UiConfiguration.class);

    @EnableConfigurationProperties(UiProperties.class)
    static class UiConfiguration {}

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

    /** Without DEALER's metrics key, or a DECK server's key, the UI doesn't start. */
    @Test
    void theUiDoesntStartWithoutItsKeys() {
        uiConfiguration.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("ui has a blank key for dealer"));
        uiConfiguration.withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("ui has a blank key for stub"));
    }

    /** The demo profile has the quick start's keys. */
    @Test
    void theDemoProfileHasTheQuickStartsKeys() {
        uiConfiguration.withPropertyValues("spring.profiles.active=demo")
                .run(context -> {
                    final var properties = context.getBean(UiProperties.class);
                    assertThat(properties.dealer().key()).isEqualTo("metrics-key");
                    assertThat(properties.decks())
                            .extracting(Endpoint::key)
                            .containsExactly("deck-key-stub", "deck-key-nebius");
                });
    }
}
