package com.strgmai.util;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * Version 7 UUIDs (RFC 9562), made as PostgreSQL's {@code uuidv7()} makes them. They are time-ordered, so new rows go
 * to the end of their primary key's index. They are for an id that the code needs before its row exists.
 */
public final class Uuids {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long NANOS_PER_MILLI = 1_000_000;
    /** The 48-bit millisecond timestamp. The version and the fraction of a millisecond come after it. */
    private static final long TIMESTAMP_MASK = 0xFFFF_FFFF_FFFFL;
    private static final int BITS_AFTER_TIMESTAMP = 16;
    private static final long VERSION_7 = 0x7000L;
    /**
     * The 12 bits after the version hold the fraction of the millisecond (RFC 9562's method 3). So ids keep their order
     * within one millisecond.
     */
    private static final long STEPS_PER_MILLI = 1L << 12;
    /** The 62 random bits after the variant. */
    private static final long RANDOM_MASK = 0x3FFF_FFFF_FFFF_FFFFL;
    private static final long VARIANT_RFC_9562 = 0x8000_0000_0000_0000L;

    private Uuids() {
    }

    /** A version 7 UUID for {@code at}: its millisecond, then the fraction of that millisecond, then random bits. */
    public static UUID uuidV7(final Instant at) {
        final long timestamp = at.toEpochMilli() & TIMESTAMP_MASK;
        final long nanosIntoMilli = at.getNano() % NANOS_PER_MILLI;
        final long fractionOfMilli = nanosIntoMilli * STEPS_PER_MILLI / NANOS_PER_MILLI;
        final long highBits = (timestamp << BITS_AFTER_TIMESTAMP) | VERSION_7 | fractionOfMilli;
        final long lowBits = (RANDOM.nextLong() & RANDOM_MASK) | VARIANT_RFC_9562;
        return new UUID(highBits, lowBits);
    }
}
