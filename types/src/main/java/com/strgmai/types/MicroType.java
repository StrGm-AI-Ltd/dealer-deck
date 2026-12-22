package com.strgmai.types;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * A value of one specific kind that has a type of its own, such as a lease id or a session id. So the compiler rejects
 * a value of one kind where another kind is expected. A microtype serializes as its plain value, so it changes no JSON.
 * Its {@code toString()} is that plain value too, for URLs, headers and logs.
 *
 * @param <T> the type of the plain value
 */
public interface MicroType<T> {
    @JsonValue
    T value();
}
