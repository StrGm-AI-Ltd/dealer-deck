package com.strgmai.types;

import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Bean validation runs {@code @Pattern} and {@code @Size} on a microtype's text, and {@code @Min} and {@code @Max} on
 * its number, as on plain values (D432). Java's
 * service loader finds the validators, so this test builds the default validator with no other setup. The server uses
 * Spring's validator instead: {@code DeckWebIntegrationTest}'s calls of {@code GET /leases?profileId=} show that it
 * finds them too.
 */
class MicroTypeValidatorsTest {
    /** A microtype with the constraints that OpenAPI Generator copies onto a query parameter. */
    private record Constrained(
            @Pattern(regexp = "[a-z-]+") @Size(min = 1, max = 7) @Nullable ModelProfileId profileId
    ) {}

    /** A microtype whose pattern has a flag. */
    private record CaseInsensitive(
            @Pattern(regexp = "[a-z-]+", flags = Pattern.Flag.CASE_INSENSITIVE)
            ModelProfileId profileId
    ) {}

    /** A microtype that takes any text, so lengths below and at a minimum above 1 can be tried. */
    private record Sized(@Size(min = 2, max = 7) LeaseId leaseId) {}

    /** Microtypes of numbers, with the bounds that OpenAPI Generator copies from a schema's minimum and maximum. */
    private record Bounded(
            @Min(5) @Max(10) Priority priority,
            @Max(1024) @Nullable MemoryBytes memoryBytes
    ) {}

    private static Set<String> violatedConstraints(final Object constrained) {
        try (final var validatorFactory = Validation.buildDefaultValidatorFactory()) {
            return validatorFactory.getValidator()
                    .validate(constrained)
                    .stream()
                    .map(ConstraintViolation::getConstraintDescriptor)
                    .map(descriptor -> descriptor.getAnnotation().annotationType().getSimpleName())
                    .collect(toSet());
        }
    }

    @Test
    void textInTheFormPasses() {
        assertThat(violatedConstraints(new Constrained(new ModelProfileId("small-a")))).isEmpty();
    }

    @Test
    void aMissingValuePasses() {
        assertThat(violatedConstraints(new Constrained(null))).isEmpty();
    }

    @Test
    void textThatBreaksThePatternFails() {
        assertThat(violatedConstraints(new Constrained(new ModelProfileId("Small-A"))))
                .containsExactly("Pattern");
    }

    @Test
    void aPatternsFlagsApply() {
        assertThat(violatedConstraints(new CaseInsensitive(new ModelProfileId("Small-A"))))
                .isEmpty();
    }

    @Test
    void textThatIsTooLongOrTooShortFails() {
        assertThat(violatedConstraints(new Constrained(new ModelProfileId("small-ab"))))
                .containsExactly("Size");
        assertThat(violatedConstraints(new Sized(new LeaseId("a"))))
                .containsExactly("Size");
        assertThat(violatedConstraints(new Sized(new LeaseId("")))).containsExactly("Size");
    }

    @Test
    void aNumberAtEachBoundPasses() {
        assertThat(violatedConstraints(new Bounded(new Priority(5), new MemoryBytes(1024L))))
                .isEmpty();
        assertThat(violatedConstraints(new Bounded(new Priority(10), null))).isEmpty();
    }

    @Test
    void aNumberOutsideItsBoundsFails() {
        assertThat(violatedConstraints(new Bounded(new Priority(4), null))).containsExactly("Min");
        assertThat(violatedConstraints(new Bounded(new Priority(11), null))).containsExactly("Max");
        assertThat(violatedConstraints(new Bounded(new Priority(5), new MemoryBytes(1025L))))
                .containsExactly("Max");
    }

    @Test
    void textAtEachLimitPasses() {
        assertThat(violatedConstraints(new Sized(new LeaseId("ab")))).isEmpty();
        assertThat(violatedConstraints(new Sized(new LeaseId("abcdefg")))).isEmpty();
    }
}
