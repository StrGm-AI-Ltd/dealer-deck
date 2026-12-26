package com.strgmai.dealer.ui.config;

import static com.strgmai.util.UniqueNames.requireUniqueIgnoringCase;

import com.strgmai.types.ApiKey;
import com.strgmai.types.ServerName;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("ui")
public record UiProperties(
        Endpoint dealer,
        List<DeckServerConfig> decks,
        int refreshMillis,
        int connectTimeoutSeconds,
        int readTimeoutSeconds
) {
    /**
     * The UI keys each DECK server's client by its name. So a second server with the same name would hide the first
     * (#565).
     */
    public UiProperties {
        requireUniqueIgnoringCase(
                decks.stream()
                        .map(DeckServerConfig::name)
                        .toList(),
                ServerName::caseFolded,
                "ui.decks",
                "DECK server"
        );
    }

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

    /**
     * A DECK server that the UI reads. Its name has the form of a DECK server's name (D432). Its key has no default: a
     * missing or short one stops the UI at startup (#413).
     */
    public record DeckServerConfig(ServerName name, String url, ApiKey key) {
        /**
         * The configuration's form: the key bound as text, so that a refused key is never printed (#534). A list entry
         * without its key binds it as null.
         */
        @ConstructorBinding
        public DeckServerConfig(
                final ServerName name,
                final String url,
                final @Nullable String key
        ) {
            this(name, url, ApiKey.fromConfiguration(key, "ui has no key for " + name));
        }
    }
}
