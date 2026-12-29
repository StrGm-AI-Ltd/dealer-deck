package com.strgmai.dealer.model;

import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import java.util.concurrent.CompletableFuture;

/**
 * A session's request for a lease, queued until dispatch can place it. A session queues one lease request at a time.
 * The session's other requests wait for the queued request's {@code requestPlacement} (#64).
 *
 * @param arrival when the request that queued it arrived, which orders lease requests of equal priority
 * @param requestPlacement completed with the request's placement when dispatch places the request. Cancelled when the
 *     request's own thread stops waiting for the placement, because the request's client has gone
 */
public record LeaseRequest(
        Session session,
        ModelName modelName,
        Priority requestPriority,
        RequestArrival arrival,
        CompletableFuture<RequestPlacement> requestPlacement
) {

    public LeaseRequest(
            final Session session,
            final ModelName modelName,
            final Priority requestPriority,
            final RequestArrival arrival
    ) {
        this(session, modelName, requestPriority, arrival, new CompletableFuture<>());
    }
}
