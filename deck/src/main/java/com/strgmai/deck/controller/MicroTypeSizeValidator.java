package com.strgmai.deck.controller;

import com.strgmai.types.MicroType;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Size;
import org.jspecify.annotations.Nullable;

/**
 * Checks {@link Size} on a microtype's text. OpenAPI Generator copies a schema's {@code minLength} and
 * {@code maxLength} onto a query parameter whose type is the microtype. It copies the pattern the same way (see
 * {@link MicroTypePatternValidator}).
 */
public class MicroTypeSizeValidator implements ConstraintValidator<Size, MicroType<String>> {
    private int minLength;
    private int maxLength;

    @Override
    public void initialize(final Size constraint) {
        minLength = constraint.min();
        maxLength = constraint.max();
    }

    /** A missing value passes, as for text: whether a parameter is required is a constraint of its own. */
    @Override
    public boolean isValid(
            final @Nullable MicroType<String> value,
            final ConstraintValidatorContext context
    ) {
        if (value == null) {
            return true;
        }
        final var length = value.value().length();
        return length >= minLength && length <= maxLength;
    }
}
