package com.strgmai.deck.local.config;

import com.strgmai.deck.local.model.LocalSettings;
import com.strgmai.deck.service.DeckSettingsVerifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * This server's settings, read once at startup, as Spring makes its singletons: a LOCAL server doesn't start on settings
 * that aren't LOCAL, or that name a provider (#414).
 */
@Configuration(proxyBeanMethods = false)
public class LocalSettingsConfiguration {
    @Bean
    LocalSettings localSettings(final DeckSettingsVerifier deckSettingsVerifier) {
        return LocalSettings.of(deckSettingsVerifier.requiredSettings());
    }
}
