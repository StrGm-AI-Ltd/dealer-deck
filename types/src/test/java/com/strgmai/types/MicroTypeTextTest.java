package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.MicroTypeEqualityTest.Samples;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * A microtype reads as its plain value: in text (URLs, headers, logs) and in JSON, where the wire format doesn't
 * change.
 */
class MicroTypeTextTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @MethodSource("com.strgmai.types.MicroTypeEqualityTest#microTypes")
    void itsTextIsItsValue(final Samples samples) {
        assertThat(samples.microType().toString())
                .isEqualTo(String.valueOf(samples.microType().value()));
    }

    @ParameterizedTest
    @MethodSource("com.strgmai.types.MicroTypeEqualityTest#microTypes")
    void itsJsonIsItsPlainValueAndReadsBack(final Samples samples) {
        final var json = JSON.writeValueAsString(samples.microType());
        assertThat(json).isEqualTo(JSON.writeValueAsString(samples.microType().value()));
        assertThat(JSON.readValue(json, samples.microType().getClass()))
                .isEqualTo(samples.microType());
    }

    @Test
    void aSessionsReferenceNamesItsClientAndItsId() {
        assertThat(SessionRef.of(new ClientName("agent-a"), new SessionId("s-1")))
                .isEqualTo(new SessionRef("agent-a/s-1"));
    }
}
