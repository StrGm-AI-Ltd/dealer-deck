package com.strgmai.deck.model;

import com.strgmai.deck.api.model.Implementation;
import com.strgmai.types.ServerName;
import java.util.List;

/** The profiles a DECK server offers, with the server's name and implementation. */
public record OfferedProfiles(
        ServerName serverName,
        Implementation implementation,
        List<OfferedProfile> profiles
) {}
