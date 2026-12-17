package com.strgmai.samples.database.broken.service;

import com.strgmai.samples.database.broken.jooq.Tables;

/** Breaks the rule: a service uses jOOQ's classes. */
public final class Leases {
    public String table() {
        return Tables.lease();
    }
}
