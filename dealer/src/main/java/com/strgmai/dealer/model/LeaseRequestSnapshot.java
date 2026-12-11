package com.strgmai.dealer.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A queued lease request at one moment: whose it is, what it asks for, how long it has waited, and the profile being
 * drained for it ({@code server/profile}), if any.
 */
public record LeaseRequestSnapshot(
        ClientName clientName,
        SessionId sessionId,
        ModelName modelName,
        Priority clientPriority,
        Priority requestPriority,
        Duration waiting,
        @Nullable String reservedProfile
) {}
