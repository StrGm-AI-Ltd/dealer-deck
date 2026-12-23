package com.strgmai.dealer.ui.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.dealer.ui.config.UiProperties.Endpoint;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

/**
 * The keys that the UI sends come from its deployment, or from the demo's settings. Its application.yml has none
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

    /** Without DEALER's metrics key, the UI doesn't start. */
    @Test
    void theUiDoesntStartWithoutItsKey() {
        uiContextRunner.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("ui has no key for dealer"));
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

    /** The demo's settings, outside the jar, have the quick start's keys and servers, on this computer. */
    @Test
    void theDemoHasTheQuickStartsKeys() {
        uiContextRunner.withPropertyValues(
                        "spring.config.additional-location=file:../demo/dealer-ui.yml"
                )
                .run(context -> {
                    final var properties = context.getBean(UiProperties.class);
                    assertThat(properties.dealer().key()).isEqualTo("metrics-key");
                    assertThat(properties.decks())
                            .extracting(Endpoint::key)
                            .containsExactly("deck-key-stub", "deck-key-nebius");
                    assertThat(context.getEnvironment().getProperty("server.address"))
                            .isEqualTo("127.0.0.1");
                });
    }
}
