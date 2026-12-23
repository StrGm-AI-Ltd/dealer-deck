package com.strgmai.deck.stub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.strgmai.deck.config.DeckProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The stub's key comes from its deployment, or from the demo profile. Its application.yml has none (#413). */
class DeckStubKeyTest {
    /** The stub's configuration as it starts: its application.yml, and what a test adds. */
    private final ApplicationContextRunner stubConfiguration = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(KeyConfiguration.class);

    @EnableConfigurationProperties(DeckProperties.class)
    static class KeyConfiguration {}

    /** An environment variable would win over what a test sets in the configuration's files. */
    @BeforeEach
    void noKeyVariableIsSet() {
        assumeTrue(
                System.getenv("DECK_STUB_KEY") == null,
                "DECK_STUB_KEY is set in this test's environment"
        );
    }

    /**
     * Without DECK_STUB_KEY, the key is empty, and the server doesn't start. The key's placeholder has an empty
     * default. Without that default, Spring Boot would bind the placeholder's own text, which is published here. If the
     * variable is set but empty, the server doesn't start either.
     */
    @Test
    void theStubDoesntStartWithoutAKey() {
        stubConfiguration.run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("deck.api-key must not be blank"));
        stubConfiguration.withPropertyValues("DECK_STUB_KEY=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("deck.api-key must not be blank"));
    }

    /** The demo profile gives the stub the quick start's key. */
    @Test
    void theDemoProfileHasTheQuickStartsKey() {
        stubConfiguration.withPropertyValues("spring.profiles.active=demo")
                .run(context -> assertThat(context.getBean(DeckProperties.class).apiKey())
                        .isEqualTo("deck-key-stub"));
    }
}
