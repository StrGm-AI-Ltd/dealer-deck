package com.strgmai.deck.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;

/** DECK's key: a refused key stops the start, and never reaches Spring Boot's report of it (#534). */
@ExtendWith(OutputCaptureExtension.class)
class DeckPropertiesTest {
    /** A real key, only shorter than the rule allows: a deployment that upgrades could hold one. */
    private static final String SHORT_REAL_KEY = "a-real-but-short-key-123";

    @EnableConfigurationProperties(DeckProperties.class)
    static class DeckPropertiesBinding {}

    /** A start of DECK's configuration alone, as the server starts it, without the machine's environment. */
    private static void start(final String... arguments) {
        final var application = new SpringApplication(DeckPropertiesBinding.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        final var environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);
        application.run(arguments);
    }

    @Test
    void aShortKeyStopsTheStartWithoutBeingPrinted(final CapturedOutput output) {
        assertThatThrownBy(() -> start("--deck.api-key=" + SHORT_REAL_KEY, "--deck.server-name=x"))
                .hasRootCauseMessage(
                        "An API key needs at least 32 characters, for example from `openssl rand -hex 32`"
                );
        assertThat(output.toString())
                .contains("APPLICATION FAILED TO START")
                .doesNotContain(SHORT_REAL_KEY);
    }

    /** DECK's name goes unchanged into DEALER's headers and comment, so a name in another form stops DECK (D432). */
    @Test
    void aServerNameInAnotherFormStopsTheStart() {
        assertThatThrownBy(() -> start(
                "--deck.api-key=the-deck-key-of-at-least-32-characters",
                "--deck.server-name=the boards"
        ))
                .hasStackTraceContaining("Failed to bind properties under 'deck.server-name'")
                .hasRootCauseMessage(
                        "A DECK server's name must have 1 to 128 characters: a letter or a digit, then letters, "
                                + "digits, dots, underscores, colons, slashes or hyphens"
                );
    }

    /** A configuration without the key at all, for example one that replaces the jar's application.yml. */
    @Test
    void aMissingKeyStopsTheStart() {
        assertThatThrownBy(() -> start("--deck.server-name=stub"))
                .hasRootCauseMessage("deck.api-key is missing");
    }
}
