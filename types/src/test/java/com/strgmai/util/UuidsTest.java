package com.strgmai.util;

import static com.strgmai.util.Uuids.uuidV7;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class UuidsTest {
    private static final Instant AT = Instant.parse("2026-12-15T09:30:00.123Z");
    private static final int BITS_AFTER_TIMESTAMP = 16;
    private static final long FRACTION_OF_MILLI_MASK = 0xFFFL;
    private static final int IDS_OF_ONE_INSTANT = 100;

    @Test
    void itsVersionIs7AndItsVariantRfc9562s() {
        final var uuid = uuidV7(AT);

        assertThat(uuid.version()).isEqualTo(7);
        assertThat(uuid.variant()).isEqualTo(2);
    }

    @Test
    void itStartsWithItsMillisecond() {
        assertThat(uuidV7(AT).getMostSignificantBits() >>> BITS_AFTER_TIMESTAMP)
                .isEqualTo(AT.toEpochMilli());
    }

    @Test
    void theFractionOfItsMillisecondFollowsTheVersion() {
        final var halfAMillisecondOn = AT.plus(Duration.ofNanos(500_000));

        assertThat(uuidV7(halfAMillisecondOn).getMostSignificantBits() & FRACTION_OF_MILLI_MASK)
                .isEqualTo(2048);
        assertThat(uuidV7(AT).getMostSignificantBits() & FRACTION_OF_MILLI_MASK).isZero();
    }

    @Test
    void aLaterInstantMakesALargerId() {
        final var withinTheMillisecond = AT.plus(Duration.ofNanos(250_000));
        final var aMillisecondLater = AT.plusMillis(1);

        final var highBitsAt = uuidV7(AT).getMostSignificantBits();
        final var highBitsWithin = uuidV7(withinTheMillisecond).getMostSignificantBits();
        final var highBitsLater = uuidV7(aMillisecondLater).getMostSignificantBits();

        assertThat(highBitsWithin).isGreaterThan(highBitsAt);
        assertThat(highBitsLater).isGreaterThan(highBitsWithin);
    }

    @Test
    void idsOfOneInstantAreAllDifferent() {
        assertThat(IntStream.range(0, IDS_OF_ONE_INSTANT)
                .mapToObj(index -> uuidV7(AT))
                .distinct()
                .count()).isEqualTo(IDS_OF_ONE_INSTANT);
    }
}
