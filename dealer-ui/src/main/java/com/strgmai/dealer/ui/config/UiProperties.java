package com.strgmai.dealer.ui.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ui")
public record UiProperties(
        Endpoint dealer,
        List<Endpoint> decks,
        int refreshMillis,
        int connectTimeoutSeconds,
        int readTimeoutSeconds
) {
    /** A server that the UI reads. Its key has no default, and a blank one stops the UI at startup (#413). */
    public record Endpoint(String name, String url, String key) {
        public Endpoint {
            // a list entry without its key binds it as null
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("ui has no key for " + name);
            }
        }
    }
}
