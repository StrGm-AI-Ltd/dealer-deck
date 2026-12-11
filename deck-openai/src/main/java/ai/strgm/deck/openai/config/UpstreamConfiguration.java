package ai.strgm.deck.openai.config;

import ai.strgm.deck.openai.model.UpstreamSettings;
import ai.strgm.deck.service.DeckSettingsVerifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The provider this server sends its requests to, read once from its settings at startup. */
@Configuration(proxyBeanMethods = false)
public class UpstreamConfiguration {
    @Bean
    UpstreamSettings upstreamSettings(final DeckSettingsVerifier deckSettingsVerifier) {
        return UpstreamSettings.of(deckSettingsVerifier.requiredSettings());
    }
}
