package com.strgmai.samples.generated.broken.service;

import com.strgmai.samples.generated.api.model.LeaseDto;

/** Breaks the rule: a service uses a generated model. */
public final class Leases {
    public String id() {
        return new LeaseDto().id();
    }
}
