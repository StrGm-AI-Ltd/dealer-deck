package com.strgmai.samples.database.kept.repository;

import com.strgmai.samples.database.kept.jooq.Tables;

/** A repository may use jOOQ's classes. */
public final class LeaseRepository {
    public String table() {
        return Tables.LEASE;
    }
}
