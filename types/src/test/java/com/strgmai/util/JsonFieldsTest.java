package com.strgmai.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A field that's missing or of another type reads as empty, zero or false. A field of the right type reads as its
 * value.
 */
class JsonFieldsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNode FIELDS = JSON.readTree("""
            {"text": "hello", "number": 42, "flag": true, "off": false, "nothing": null, "object": {"a": 1}, "array": [1, 2]}""");

    @Test
    void textReadsAValueAsItsTextAndAContainerAsItsJson() {
        assertThat(JsonFields.text(FIELDS.path("text"))).isEqualTo("hello");
        assertThat(JsonFields.text(FIELDS.path("number"))).isEqualTo("42");
        assertThat(JsonFields.text(FIELDS.path("object"))).isEqualTo("{\"a\":1}");
        assertThat(JsonFields.text(FIELDS.path("array"))).isEqualTo("[1,2]");
    }

    @Test
    void textOfNothingIsEmpty() {
        assertThat(JsonFields.text(FIELDS.path("missing"))).isEmpty();
        assertThat(JsonFields.text(FIELDS.path("nothing"))).isEmpty();
        assertThat(JsonFields.text(null)).isEmpty();
    }

    @Test
    void numberReadsANumberAndZeroOtherwise() {
        assertThat(JsonFields.number(FIELDS.path("number"))).isEqualTo(42);
        assertThat(JsonFields.number(FIELDS.path("text"))).isZero();
        assertThat(JsonFields.number(FIELDS.path("missing"))).isZero();
        assertThat(JsonFields.number(null)).isZero();
    }

    @Test
    void boolReadsABooleanAndFalseOtherwise() {
        assertThat(JsonFields.bool(FIELDS.path("flag"))).isTrue();
        assertThat(JsonFields.bool(FIELDS.path("off"))).isFalse();
        assertThat(JsonFields.bool(FIELDS.path("text"))).isFalse();
        assertThat(JsonFields.bool(FIELDS.path("missing"))).isFalse();
        assertThat(JsonFields.bool(null)).isFalse();
    }
}
