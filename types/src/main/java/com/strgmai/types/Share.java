package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * A part of a split model's layers, which DECK plans for one worker: above 0 and at most 1, and the parts of one model
 * add up to 1. A model on one worker has {@link #WHOLE}. Creating one outside its bounds, or from NaN, throws. For
 * example, {@code 0.55}.
 */
public record Share(Double value) implements MicroType<Double> {
    /** All of a model's layers, on one worker. */
    public static final Share WHOLE = new Share(1.0);

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public Share {
        requireNonNull(value, "value");
        // written so that NaN, which fails every comparison, fails it too
        if (!(value > 0 && value <= 1)) {
            throw new IllegalArgumentException(
                    "A share must be above 0 and at most 1, not " + value
            );
        }
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
