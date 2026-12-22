package com.strgmai.util;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Reading the fields of OpenAI-style JSON. A field that's missing, or that has another type, reads as empty, zero or
 * false. A missing field is a missing node, or no node at all.
 */
public final class JsonFields {
    private JsonFields() {}

    /**
     * A field's text: a value's own text, or the JSON of an object or an array. The text is empty when the field is
     * missing or null.
     */
    public static String text(final @Nullable JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? "" : node.isValueNode() ? node.asString() : node.toString();
    }

    /** A number field's value, or zero. */
    public static long number(final @Nullable JsonNode node) {
        return node != null && node.isNumber() ? node.longValue() : 0;
    }

    /** A boolean field's value, or false. */
    public static boolean bool(final @Nullable JsonNode node) {
        return node != null && node.isBoolean() && node.booleanValue();
    }
}
