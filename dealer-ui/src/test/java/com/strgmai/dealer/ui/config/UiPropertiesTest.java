package com.strgmai.dealer.ui.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.dealer.ui.config.UiProperties.DeckServerConfig;
import com.strgmai.types.ApiKey;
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
                .hasMessage(
                        "An API key needs at least 32 characters, for example from `openssl rand -hex 32`"
                ));
    }

    /** A DECK server set without its key stops the UI, as a list entry binds a missing key as null. */
    @Test
    void aDeckServerWithoutAKeyStopsTheUi() {
        uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key-of-at-least-32-characters",
                        "ui.decks[0].name=boards",
                        "ui.decks[0].url=http://deck-local:8084"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("ui has no key for boards"));
    }

    /**
     * Two DECK servers with one name would hide the first, since the UI keys each server's client by its name (#565).
     * Names that differ only in case are one name in the domain model (D306), so they stop the UI too.
     */
    @Test
    void twoDeckServersWithOneNameStopTheUi() {
        List.of("boards", "Boards").forEach(secondName -> uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key-of-at-least-32-characters",
                        "ui.decks[0].name=boards",
                        "ui.decks[0].url=http://deck-local:8084",
                        "ui.decks[0].key=the-boards-key-of-at-least-32-characters",
                        "ui.decks[1].name=" + secondName,
                        "ui.decks[1].url=http://deck-other:8084",
                        "ui.decks[1].key=the-other-key-of-at-least-32-characters"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(
                                "ui.decks gives boards and " + secondName
                                        + " one name: each DECK server needs its own, even when case is ignored"
                        )));
    }

    /** A DECK server's name in another form stops the UI, as it stops DEALER (D432). */
    @Test
    void aDeckServerNameInAnotherFormStopsTheUi() {
        uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key-of-at-least-32-characters",
                        "ui.decks[0].name=the boards",
                        "ui.decks[0].url=http://deck-local:8084",
                        "ui.decks[0].key=the-boards-key-of-at-least-32-characters"
                )
                .run(context -> assertThat(context)
                        .getFailure()
                        .hasStackTraceContaining(
                                "Failed to bind properties under 'ui.decks[0].name'"
                        )
                        .rootCause()
                        .hasMessageStartingWith(
                                "A DECK server's name must have 1 to 128 characters"
                        ));
    }

    /** With only its key, the UI starts, and reads no DECK server. */
    @Test
    void byDefaultTheUiHasNoDeckServers() {
        uiContextRunner.withPropertyValues(
                        "DEALER_METRICS_KEY=the-metrics-key-of-at-least-32-characters"
                )
                .run(context -> assertThat(context.getBean(UiProperties.class).decks()).isEmpty());
    }

    /** The demo's settings, outside the jar, have the quick start's keys and servers, on this computer. */
    @Test
    void theDemoHasTheQuickStartsKeys() {
        uiContextRunner.withPropertyValues(
                        "spring.config.additional-location=file:../demo/dealer-ui.yml"
                )
                .run(context -> {
                    final var properties = context.getBean(UiProperties.class);
                    assertThat(properties.dealer().key())
                            .isEqualTo(new ApiKey("demo-metrics-key-published-in-this-repository"));
                    assertThat(properties.decks())
                            .extracting(DeckServerConfig::key)
                            .containsExactly(
                                    new ApiKey("demo-deck-stub-key-published-in-this-repository"),
                                    new ApiKey("demo-deck-nebius-key-published-in-this-repository")
                            );
                    assertThat(context.getEnvironment().getProperty("server.address"))
                            .isEqualTo("127.0.0.1");
                });
    }

    /** A real key, only shorter than the rule allows: a deployment that upgrades could hold one. */
    private static final String SHORT_REAL_KEY = "a-real-but-short-key-123";

    /** A short key stops the UI's start, and Spring Boot's report of the failed start never prints it (#534). */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aShortKeyStopsTheStartWithoutBeingPrinted(final CapturedOutput output) {
        final var application = new SpringApplication(UiPropertiesBinding.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        final var environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);
        assertThatThrownBy(() -> application.run("--DEALER_METRICS_KEY=" + SHORT_REAL_KEY))
                .hasRootCauseMessage(
                        "An API key needs at least 32 characters, for example from `openssl rand -hex 32`"
                );
        assertThat(output.toString())
                .contains("APPLICATION FAILED TO START")
                .doesNotContain(SHORT_REAL_KEY);
    }
}
