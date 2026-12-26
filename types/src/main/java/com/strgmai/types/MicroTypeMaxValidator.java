package com.strgmai.types;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Max;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/**
 * Checks {@link Max} on a microtype's number. OpenAPI Generator copies a schema's {@code maximum} onto a parameter
 * whose type is the microtype, such as DEALER's {@code X-Request-Priority} (see {@link MicroTypePatternValidator}).
 * The number is compared exactly, whatever its type.
 */
public class MicroTypeMaxValidator
        implements ConstraintValidator<Max, MicroType<? extends Number>> {
    private BigDecimal maximum = BigDecimal.ZERO;

    @Override
    public void initialize(final Max constraint) {
        maximum = BigDecimal.valueOf(constraint.value());
    }

    /** A missing value passes, as for a number: whether a parameter is required is a constraint of its own. */
    @Override
    public boolean isValid(
            final @Nullable MicroType<? extends Number> value,
            final ConstraintValidatorContext context
    ) {
        return value == null || new BigDecimal(value.value().toString()).compareTo(maximum) <= 0;
    }
}
