package com.strgmai.dealer.ui.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A lease request in DEALER's queue: whose it is, for which model, its priorities, and how long it has waited. It also
 * names the profile reserved for the request while capacity drains, if any.
 */
public record LeaseRequestSnapshot(
        ClientName client,
        SessionId sessionId,
        ModelName model,
        Priority clientPriority,
        Priority requestPriority,
        Duration waiting,
        @Nullable String reservedProfile
) {}
