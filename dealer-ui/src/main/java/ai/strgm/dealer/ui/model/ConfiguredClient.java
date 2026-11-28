package ai.strgm.dealer.ui.model;

import ai.strgm.types.ClientName;
import ai.strgm.types.Priority;

/** A client DEALER is configured for: its priority, and whether it may be routed to external DECK servers. */
public record ConfiguredClient(ClientName name, Priority priority, boolean externalRouting) {}
