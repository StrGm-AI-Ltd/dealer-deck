package com.strgmai.dealer;

import static com.strgmai.dealer.api.model.ServerType.EXTERNAL;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.deck.client.model.DeckProfile;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.TokenPrices;
import java.util.List;

/** The clients, DECK servers and profiles that DEALER's unit tests share. */
public final class DealerFixtures {
    /** DEALER's key for the DECK server, as an {@link ApiKey}. */
    public static final ApiKey DECK_KEY = new ApiKey("deck-key-of-at-least-32-characters");
    public static final ClientConfig AGENT_A = new ClientConfig(
            new ClientName("agent-a"),
            new ApiKey("key-agent-a-of-at-least-32-characters"),
            new Priority(50),
            true
    );
    public static final ClientConfig AGENT_B = new ClientConfig(
            new ClientName("agent-b"),
            new ApiKey("key-agent-b-of-at-least-32-characters"),
            new Priority(50),
            false
    );
    public static final ClientConfig VIP = new ClientConfig(
            new ClientName("vip"),
            new ApiKey("key-vip-of-at-least-32-characters"),
            new Priority(80),
            false
    );
    public static final DeckServerRef STUB = new DeckServerRef(
            new DeckServerConfig(new ServerName("stub"), "http://stub", LOCAL, DECK_KEY, null)
    );
    public static final DeckServerRef NEBIUS = new DeckServerRef(
            new DeckServerConfig(
                    new ServerName("nebius"),
                    "http://nebius",
                    EXTERNAL,
                    DECK_KEY,
                    "NEBIUS_API_KEY"
            )
    );
    public static final TokenPrices PRICES = new TokenPrices(1.0, 0.5, 2.0);
    public static final ModelProfileRef SMALL_A = new ModelProfileRef(
            STUB,
            new DeckProfile(
                    new ModelProfileId("small-a"),
                    new ModelName("stub/small-a"),
                    32_768,
                    TokenPrices.NONE,
                    List.of(new ModelProfileId("large"))
            )
    );
    public static final ModelProfileRef SMALL_B = new ModelProfileRef(
            STUB,
            new DeckProfile(
                    new ModelProfileId("small-b"),
                    new ModelName("stub/small-b"),
                    32_768,
                    TokenPrices.NONE,
                    List.of(new ModelProfileId("large"))
            )
    );
    public static final ModelProfileRef LARGE = new ModelProfileRef(
            STUB,
            new DeckProfile(
                    new ModelProfileId("large"),
                    new ModelName("stub/large"),
                    131_072,
                    TokenPrices.NONE,
                    List.of(new ModelProfileId("small-a"), new ModelProfileId("small-b"))
            )
    );
    public static final ModelProfileRef QWEN = new ModelProfileRef(
            NEBIUS,
            new DeckProfile(
                    new ModelProfileId("nebius/Qwen3"),
                    new ModelName("nebius/Qwen3"),
                    262_144,
                    PRICES,
                    List.of()
            )
    );

    private DealerFixtures() {}
}
