package com.strgmai.deck.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Bean validation runs {@code @Pattern} and {@code @Size} on a microtype's text, as on plain text. The validators are
 * found through Java's service loader, so this test uses the default validator, as the server does (D432).
 */
class MicroTypeValidatorsTest {
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory()
            .getValidator();

    /** A microtype with the constraints that OpenAPI Generator copies onto a query parameter. */
    private record Constrained(
            @Pattern(regexp = "[a-z-]+") @Size(min = 1, max = 7) @Nullable ModelProfileId profileId
    ) {}

    /** A microtype that takes any text, so a size below the minimum can be tried. */
    private record Sized(@Size(min = 1, max = 7) LeaseId leaseId) {}

    private static Set<String> violatedConstraints(final Object constrained) {
        return VALIDATOR.validate(constrained)
                .stream()
                .map(ConstraintViolation::getConstraintDescriptor)
                .map(descriptor -> descriptor.getAnnotation().annotationType().getSimpleName())
                .collect(Collectors.toSet());
    }

    @Test
    void textInTheFormPasses() {
        assertThat(VALIDATOR.validate(new Constrained(new ModelProfileId("small-a")))).isEmpty();
    }

    @Test
    void aMissingValuePasses() {
        assertThat(VALIDATOR.validate(new Constrained(null))).isEmpty();
    }

    @Test
    void textThatBreaksThePatternFails() {
        assertThat(violatedConstraints(new Constrained(new ModelProfileId("Small-A"))))
                .containsExactly("Pattern");
    }

    @Test
    void textThatIsTooLongOrTooShortFails() {
        assertThat(violatedConstraints(new Constrained(new ModelProfileId("small-ab"))))
                .containsExactly("Size");
        assertThat(violatedConstraints(new Sized(new LeaseId(""))))
                .containsExactly("Size");
    }
}
