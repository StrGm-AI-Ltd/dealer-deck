package ai.strgm.dealer;

import ai.strgm.dealer.api.model.ServerType;
import ai.strgm.dealer.config.DealerProperties.ClientConfig;
import ai.strgm.dealer.config.DealerProperties.DeckServerConfig;
import ai.strgm.dealer.model.DeckServerRef;
import ai.strgm.dealer.model.ModelProfileRef;
import ai.strgm.deck.client.model.DeckProfile;
import ai.strgm.types.ClientName;
import ai.strgm.types.ModelName;
import ai.strgm.types.Priority;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import ai.strgm.types.TokenPrices;
import java.util.List;

/** The clients, DECK servers and profiles DEALER's unit tests share. */
public final class DealerFixtures {
    public static final ClientConfig AGENT_A = new ClientConfig(new ClientName("agent-a"), "key-agent-a", new Priority(50), true);
    public static final ClientConfig AGENT_B = new ClientConfig(new ClientName("agent-b"), "key-agent-b", new Priority(50), false);
    public static final ClientConfig VIP = new ClientConfig(new ClientName("vip"), "key-vip", new Priority(80), false);
    public static final DeckServerRef STUB = new DeckServerRef(new DeckServerConfig(new ServerName("stub"), "http://stub", ServerType.LOCAL, "deck-key", null));
    public static final DeckServerRef NEBIUS = new DeckServerRef(new DeckServerConfig(new ServerName("nebius"), "http://nebius", ServerType.EXTERNAL,
            "deck-key", "NEBIUS_API_KEY"));
    public static final TokenPrices PRICES = new TokenPrices(1.0, 0.5, 2.0);
    public static final ModelProfileRef SMALL_A = new ModelProfileRef(STUB, new DeckProfile(new ProfileId("small-a"), new ModelName("stub/small-a"),
            32_768, TokenPrices.NONE, List.of(new ProfileId("large"))));
    public static final ModelProfileRef SMALL_B = new ModelProfileRef(STUB, new DeckProfile(new ProfileId("small-b"), new ModelName("stub/small-b"),
            32_768, TokenPrices.NONE, List.of(new ProfileId("large"))));
    public static final ModelProfileRef LARGE = new ModelProfileRef(STUB, new DeckProfile(new ProfileId("large"), new ModelName("stub/large"),
            131_072, TokenPrices.NONE, List.of(new ProfileId("small-a"), new ProfileId("small-b"))));
    public static final ModelProfileRef QWEN = new ModelProfileRef(NEBIUS, new DeckProfile(new ProfileId("nebius/Qwen3"), new ModelName("nebius/Qwen3"),
            262_144, PRICES, List.of()));

    private DealerFixtures() {}
}
