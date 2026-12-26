package com.strgmai.deck.controller;

import com.strgmai.types.MicroType;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checks {@link Pattern} on a microtype's text. The API documents give a name's schema a pattern (D432). OpenAPI
 * Generator copies it onto a query parameter whose type is the microtype, such as {@code GET /leases?profileId=}, and
 * bean validation checks a pattern only on text. Without this validator, such a call failed with {@code HV000030}.
 * Hibernate Validator finds it through Java's service loader, as {@code META-INF/services} lists it.
 */
public class MicroTypePatternValidator implements ConstraintValidator<Pattern, MicroType<String>> {
    private String regexp = "";

    @Override
    public void initialize(final Pattern constraint) {
        regexp = constraint.regexp();
    }

    /** A missing value passes, as for text: whether a parameter is required is a constraint of its own. */
    @Override
    public boolean isValid(
            final @Nullable MicroType<String> value,
            final ConstraintValidatorContext context
    ) {
        return value == null || value.value().matches(regexp);
    }
}
