package com.strgmai.types;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Min;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * Checks {@link Min} on a microtype's number. OpenAPI Generator copies a schema's {@code minimum} onto a parameter
 * whose type is the microtype, such as DEALER's {@code X-Request-Priority} (see {@link MicroTypePatternValidator}).
 * The number is compared exactly, whatever its type.
 */
public class MicroTypeMinValidator
        implements ConstraintValidator<Min, MicroType<? extends Number>> {
    private BigDecimal minimum = BigDecimal.ZERO;

    @Override
    public void initialize(final Min constraint) {
        minimum = BigDecimal.valueOf(constraint.value());
    }

    /** A missing value passes, as for a number: whether a parameter is required is a constraint of its own. */
    @Override
    public boolean isValid(
            final @Nullable MicroType<? extends Number> value,
            final ConstraintValidatorContext context
    ) {
        return value == null || new BigDecimal(value.value().toString()).compareTo(minimum) >= 0;
    }
}
