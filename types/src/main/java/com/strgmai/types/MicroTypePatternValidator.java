package com.strgmai.types;

import static java.util.Arrays.stream;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.constraints.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checks {@link Pattern} on a microtype's text. The API documents give a name's schema a pattern (D432). OpenAPI
 * Generator copies it onto a parameter whose type is the microtype, such as {@code GET /leases?profileId=}, and bean
 * validation checks a pattern only on text. Without this validator, such a call failed with {@code HV000030}. Hibernate
 * Validator finds it through Java's service loader, as {@code META-INF/services} lists it, in each service that has
 * bean validation. {@code GeneratedConstraintsTest} checks that every generated constraint has a validator.
 */
public class MicroTypePatternValidator implements ConstraintValidator<Pattern, MicroType<String>> {
    /** The constraint's regular expression with its flags, compiled once. {@link #initialize} sets it first. */
    private java.util.regex.Pattern compiledPattern = java.util.regex.Pattern.compile("");

    @Override
    public void initialize(final Pattern constraint) {
        final var flags = stream(constraint.flags())
                .mapToInt(Pattern.Flag::getValue)
                .reduce(0, (combinedFlags, flag) -> combinedFlags | flag);
        compiledPattern = java.util.regex.Pattern.compile(constraint.regexp(), flags);
    }

    /** A missing value passes, as for text: whether a parameter is required is a constraint of its own. */
    @Override
    public boolean isValid(
            final @Nullable MicroType<String> value,
            final ConstraintValidatorContext context
    ) {
        return value == null || compiledPattern.matcher(value.value()).matches();
    }
}
