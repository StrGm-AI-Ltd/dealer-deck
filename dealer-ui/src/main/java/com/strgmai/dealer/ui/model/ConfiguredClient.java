package com.strgmai.dealer.ui.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.Priority;

/** A client that DEALER is configured for: its priority, and whether it may be routed to external DECK servers. */
public record ConfiguredClient(ClientName name, Priority priority, boolean externalRouting) {}
