package com.strgmai.dealer.ui.config;

import static com.strgmai.types.UniqueNames.requireUniqueIgnoringCase;

import com.strgmai.types.ApiKey;
import com.strgmai.types.ServerName;
import java.net.URI;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("ui")
public record UiProperties(
        DealerEndpoint dealer,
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
        requireUniqueIgnoringCase(decks, DeckServerConfig::name, "ui.decks", "DECK server");
    }

    /**
     * DEALER's metrics API, which the UI reads. Its key has no default: a missing or short one stops the UI at startup
     * (#413).
     */
    public record DealerEndpoint(String url, ApiKey key) {
        /** The configuration's form: the key bound as text, so that a refused key is never printed (#534). */
        @ConstructorBinding
        public DealerEndpoint(final String url, final @Nullable String key) {
            this(url, ApiKey.fromConfiguration(key, "ui.dealer has no key"));
        }
    }

    /**
     * A DECK server that the UI reads. Its name has the form of a DECK server's name (D432). Its key has no default: a
     * missing or short one stops the UI at startup (#413).
     */
    public record DeckServerConfig(ServerName name, URI url, ApiKey key) {
        /**
         * The configuration's form: the key bound as text, so that a refused key is never printed (#534). A list entry
         * without its key binds it as null.
         */
        @ConstructorBinding
        public DeckServerConfig(
                final ServerName name,
                final URI url,
                final @Nullable String key
        ) {
            this(name, url, ApiKey.fromConfiguration(key, "ui has no key for " + name));
        }
    }
}
