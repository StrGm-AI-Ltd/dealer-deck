package com.strgmai.deck.local.client;

import java.util.List;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * Reads a value of one of worker.yaml's enums, and one this DECK doesn't know as {@code unknownValue}: a newer worker may
 * add values, such as a model file's copy under way (#465) or another inference engine, which mustn't make its whole
 * answer unreadable. A value that isn't a string, outside worker.yaml, is skipped whole and reads as unknown too.
 *
 * @param <E> the generated enum
 */
final class LenientEnumReader<E extends Enum<E>> extends ValueDeserializer<@Nullable E> {
    private final List<E> knownValues;
    private final Function<E, String> wireValueOf;
    private final @Nullable E unknownValue;

    LenientEnumReader(
            final E[] knownValues,
            final Function<E, String> wireValueOf,
            final @Nullable E unknownValue
    ) {
        this.knownValues = List.of(knownValues);
        this.wireValueOf = wireValueOf;
        this.unknownValue = unknownValue;
    }

    @Override
    public @Nullable E deserialize(
            final JsonParser parser,
            final DeserializationContext context
    ) {
        if (!parser.currentToken().isScalarValue()) {
            // an object or an array: past its end, so the reader goes on with the next value
            parser.skipChildren();
            return unknownValue;
        }
        final var wireValue = parser.getValueAsString();
        return knownValues.stream()
                .filter(knownValue -> wireValueOf.apply(knownValue).equals(wireValue))
                .findFirst()
                .orElse(unknownValue);
    }
}
