package com.strgmai.dealer.model;

import com.strgmai.types.LeaseId;

/**
 * A request placed on its session's lease: the profile that it runs on, the lease's id, and when the request arrived.
 * A request placed again after its lease is lost keeps its arrival (#573).
 */
public record RequestPlacement(
        Session session,
        ModelProfileRef profileRef,
        LeaseId leaseId,
        RequestArrival arrival
) {}
