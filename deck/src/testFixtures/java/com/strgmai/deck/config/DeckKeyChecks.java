package com.strgmai.deck.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ApiKey;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

/**
 * Checks that a DECK server's key has no default (#413), shared by the DECK servers' tests. Each check binds the
 * server's real application.yml, as the server does at startup.
 */
public final class DeckKeyChecks {
    /** What {@link ApiKey} says of an empty or short key. */
    private static final String SHORT_KEY_MESSAGE =
            "An API key needs at least 32 characters, for example from `openssl rand -hex 32`";

    private DeckKeyChecks() {}

    @EnableConfigurationProperties(DeckProperties.class)
    static class DeckPropertiesBinding {}

    /**
     * A DECK server's configuration as it starts: its application.yml, and what a check adds. The machine's
     * environment is left out, so a key variable exported there can't change a check's result.
     */
    private static ApplicationContextRunner deckContextRunner() {
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment()
                        .getPropertySources()
                        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(DeckPropertiesBinding.class);
    }

    /**
     * Without {@code keyVariable}, the key is empty, and the server doesn't start. The key's placeholder has an empty
     * default. Without that default, Spring Boot would bind the placeholder's own text, which is published. If the
     * variable is set but empty, the server doesn't start either.
     */
    public static void withoutItsKeyTheServerDoesntStart(final String keyVariable) {
        deckContextRunner().run(context -> assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage(SHORT_KEY_MESSAGE));
        deckContextRunner().withPropertyValues(keyVariable + "=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage(SHORT_KEY_MESSAGE));
        final var deploymentsKey = "the-deployments-key-of-at-least-32-characters";
        deckContextRunner().withPropertyValues(keyVariable + "=" + deploymentsKey)
                .run(context -> assertThat(context.getBean(DeckProperties.class).apiKey())
                        .isEqualTo(new ApiKey(deploymentsKey)));
    }

    /**
     * The demo's settings, in {@code demo/<module>.yml} outside the jar, give the server the quick start's key. They
     * keep the server on this computer.
     */
    public static void theDemoHasTheQuickStartsKey(final String module, final String demoKey) {
        deckContextRunner().withPropertyValues(demoSettings(module))
                .run(context -> {
                    assertThat(context.getBean(DeckProperties.class).apiKey())
                            .isEqualTo(new ApiKey(demoKey));
                    assertThat(context.getEnvironment().getProperty("server.address"))
                            .isEqualTo("127.0.0.1");
                });
    }

    /** The setting that loads a module's demo settings, as demo.sh does, from the module's own directory. */
    public static String demoSettings(final String module) {
        return "spring.config.additional-location=file:../demo/" + module + ".yml";
    }
}
