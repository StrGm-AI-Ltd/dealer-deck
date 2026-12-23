package com.strgmai.dealer.ui.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.dealer.ui.config.UiProperties.Endpoint;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

/**
 * The keys that the UI sends come from its deployment, or from the demo profile. Its application.yml has none
 * (#413).
 */
class UiPropertiesTest {
    /**
     * The UI's configuration as it starts: its application.yml, and what a test adds. The machine's environment is
     * left out, so a key variable exported there can't change a test's result.
     */
    private final ApplicationContextRunner uiContextRunner = new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment()
                    .getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(UiPropertiesBinding.class);

    @EnableConfigurationProperties(UiProperties.class)
    static class UiPropertiesBinding {}

    /** Without DEALER's metrics key, or a DECK server's key, the UI doesn't start. */
    @Test
    void theUiDoesntStartWithoutItsKeys() {
        uiContextRunner.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("ui has no key for dealer"));
        uiContextRunner.withPropertyValues("DEALER_METRICS_KEY=the-metrics-key")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("ui has no key for stub"));
        uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key",
                        "DECK_STUB_KEY=the-stub-key"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("ui has no key for nebius"));
    }

    /** A DECK server set without its key stops the UI, as a list entry binds a missing key as null. */
    @Test
    void aDeckServerWithoutAKeyStopsTheUi() {
        uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key",
                        "ui.decks[0].name=boards",
                        "ui.decks[0].url=http://deck-local:8084"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("ui has no key for boards"));
    }

    /** The demo profile has the quick start's keys. */
    @Test
    void theDemoProfileHasTheQuickStartsKeys() {
        uiContextRunner.withPropertyValues("spring.profiles.active=demo")
                .run(context -> {
                    final var properties = context.getBean(UiProperties.class);
                    assertThat(properties.dealer().key()).isEqualTo("metrics-key");
                    assertThat(properties.decks())
                            .extracting(Endpoint::key)
                            .containsExactly("deck-key-stub", "deck-key-nebius");
                });
    }
}
