package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * For a split model, the part of the model's layers that DECK plans for one worker. A share is above 0 and at most 1,
 * and the shares of one model's parts add up to 1. A model on one worker has {@link #WHOLE}. Creating a share from NaN
 * or outside its bounds throws. For example, {@code 0.55}.
 */
public record Share(Double value) implements MicroType<Double> {
    /** All of a model's layers, on one worker. */
    public static final Share WHOLE = new Share(1.0);

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public Share {
        requireNonNull(value, "value");
        // NaN fails every comparison, so the check is written to make NaN fail it too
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
