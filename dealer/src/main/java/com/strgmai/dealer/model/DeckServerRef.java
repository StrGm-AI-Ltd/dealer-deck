package com.strgmai.dealer.model;

import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.types.ServerName;

/** A configured DECK server, as the scheduler refers to it. {@code DeckRegistry} makes one per server, at startup. */
public record DeckServerRef(DeckServerConfig config) {
    public boolean external() {
        return config.egress() == ServerType.EXTERNAL;
    }

    public ServerName name() {
        return config.name();
    }
}
