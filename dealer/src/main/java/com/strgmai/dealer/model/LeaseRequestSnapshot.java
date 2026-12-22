package com.strgmai.dealer.model;

import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A queued lease request at one moment: whose it is, what it asks for, and how long it has waited. If a profile is
 * being drained for the request, the snapshot also names that profile ({@code server/profile}).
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
