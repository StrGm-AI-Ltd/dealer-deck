package ai.strgm.dealer.config;

import static org.assertj.core.api.Assertions.assertThat;

import ai.strgm.types.ClientName;
import jakarta.validation.Validation;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;

/** Bean Validation checks a client name by its text, as the code generated from the DEALER document asks it to. */
class ClientNameValueExtractorTest {

    /** A client name with the document's constraints on it, as the generated code puts them. */
    private record Constrained(@Pattern(regexp = "^[a-z0-9][a-z0-9-]*$") @Size(min = 1, max = 3) ClientName name) {
    }

    @Test
    void theConstraintsApplyToTheNamesText() {
        try (var validatorFactory = Validation.buildDefaultValidatorFactory()) {
            final var validator = validatorFactory.getValidator();

            assertThat(validator.validate(new Constrained(new ClientName("vip")))).isEmpty();
            assertThat(validator.validate(new Constrained(new ClientName("agent-a"))))
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly("name");
        }
    }
}
