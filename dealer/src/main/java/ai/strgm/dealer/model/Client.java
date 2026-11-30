package ai.strgm.dealer.model;

import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;

/**
 * A client of DEALER, agent or person alike (D41), as its requests are placed: its name, its priority (only a client's
 * priority evicts) and whether its sessions may run on external DECK servers (D79). Its API key isn't part of it.
 */
public record Client(ClientName name, Priority priority, boolean externalRouting) {
}
