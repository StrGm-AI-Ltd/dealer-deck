package com.strgmai.dealer.ui.config;

import com.strgmai.types.ApiKey;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("ui")
public record UiProperties(
        Endpoint dealer,
        List<Endpoint> decks,
        int refreshMillis,
        int connectTimeoutSeconds,
        int readTimeoutSeconds
) {
    /** A server that the UI reads. Its key has no default: a missing or short one stops the UI at startup (#413). */
    public record Endpoint(String name, String url, ApiKey key) {
        /**
         * The configuration's form: the key bound as text, so that a refused key is never printed (#534). A list entry
         * without its key binds it as null.
         */
        @ConstructorBinding
        public Endpoint(final String name, final String url, final @Nullable String key) {
            this(name, url, ApiKey.fromConfiguration(key, "ui has no key for " + name));
        }
    }
}
