package com.strgmai.dealer.model;

import com.strgmai.types.LeaseId;

/** A request placed on its session's lease: the profile that it runs on, and the lease's id. */
public record RequestPlacement(Session session, ModelProfileRef profileRef, LeaseId leaseId) {}
