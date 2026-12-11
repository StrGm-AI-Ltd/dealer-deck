package com.strgmai.util;

import static com.strgmai.util.Nulls.mapNullable;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class NullsTest {
    @Test
    void aValueIsMapped() {
        // a declared type, because assertThat's overloads leave mapNullable's result type open
        final Integer length = mapNullable("lease-1", String::length);
        assertThat(length).isEqualTo(7);
    }

    @Test
    void nullStaysNullWithoutCallingTheMapper() {
        final var calls = new AtomicInteger();
        final String nothing = null;
        final Integer mapped = mapNullable(nothing, value -> calls.incrementAndGet());
        assertThat(mapped).isNull();
        assertThat(calls).hasValue(0);
    }
}
