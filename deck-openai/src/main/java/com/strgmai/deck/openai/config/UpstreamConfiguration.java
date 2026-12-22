package com.strgmai.deck.openai.config;

import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.deck.service.DeckSettingsVerifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The provider that this server sends its requests to, read once from its settings at startup. */
@Configuration(proxyBeanMethods = false)
public class UpstreamConfiguration {
    @Bean
    UpstreamSettings upstreamSettings(final DeckSettingsVerifier deckSettingsVerifier) {
        return UpstreamSettings.of(deckSettingsVerifier.requiredSettings());
    }
}
