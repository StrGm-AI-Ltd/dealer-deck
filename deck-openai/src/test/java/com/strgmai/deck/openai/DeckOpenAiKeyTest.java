package com.strgmai.deck.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.strgmai.deck.config.DeckProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The OpenAI-compatible server's key comes from its deployment, or from the demo profile. Its application.yml has none
 * (#413).
 */
class DeckOpenAiKeyTest {
    /** The OpenAI-compatible server's configuration as it starts: its application.yml, and what a test adds. */
    private final ApplicationContextRunner openAiConfiguration = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(KeyConfiguration.class);

    @EnableConfigurationProperties(DeckProperties.class)
    static class KeyConfiguration {}

    /** An environment variable would win over what a test sets in the configuration's files. */
    @BeforeEach
    void noKeyVariableIsSet() {
        assumeTrue(
                System.getenv("DECK_NEBIUS_KEY") == null,
                "DECK_NEBIUS_KEY is set in this test's environment"
        );
    }

    /**
     * Without DECK_NEBIUS_KEY, the key is empty, and the server doesn't start. The key's placeholder has an empty
     * default. Without that default, Spring Boot would bind the placeholder's own text, which is published here. If the
     * variable is set but empty, the server doesn't start either.
     */
    @Test
    void theServerDoesntStartWithoutAKey() {
        openAiConfiguration.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("deck.api-key must not be blank"));
        openAiConfiguration.withPropertyValues("DECK_NEBIUS_KEY=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("deck.api-key must not be blank"));
    }

    /** The demo profile gives the OpenAI-compatible server the quick start's key. */
    @Test
    void theDemoProfileHasTheQuickStartsKey() {
        openAiConfiguration.withPropertyValues("spring.profiles.active=demo")
                .run(context -> assertThat(context.getBean(DeckProperties.class).apiKey())
                        .isEqualTo("deck-key-nebius"));
    }
}
