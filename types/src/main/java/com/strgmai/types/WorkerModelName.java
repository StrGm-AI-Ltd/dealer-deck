package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * The name a worker's configuration gives a model. Not blank: creating one otherwise throws. For example,
 * {@code qwen4-35b-a3b}.
 */
public record WorkerModelName(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public WorkerModelName {
        requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("A worker's model name must not be blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
