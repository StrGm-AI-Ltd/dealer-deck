package com.strgmai.deck.controller;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.OpenAPIV3Parser;
import org.junit.jupiter.api.Test;

/**
 * The schemas in {@code common.yaml} state the same form as the records that hold the names (D432). OpenAPI Generator
 * copies each schema's pattern and lengths onto the checks it generates. So a schema that drifted from its record would
 * refuse a name that the record accepts, or let through one that the record refuses.
 */
class NameSchemasTest {
    private static Schema<?> commonSchema(final String name) {
        final var schemas = new OpenAPIV3Parser().read("static/openapi/common.yaml")
                .getComponents()
                .getSchemas();
        return requireNonNull(schemas.get(name), "common.yaml defines " + name);
    }

    @Test
    void theServerNameSchemaStatesItsRecordsForm() {
        final var schema = commonSchema("ServerName");
        assertThat(schema.getPattern()).isEqualTo(ServerName.PATTERN);
        assertThat(schema.getMinLength()).isEqualTo(1);
        assertThat(schema.getMaxLength()).isEqualTo(ServerName.MAX_LENGTH);
    }

    @Test
    void theModelProfileIdSchemaStatesItsRecordsForm() {
        final var schema = commonSchema("ModelProfileId");
        assertThat(schema.getPattern()).isEqualTo(ModelProfileId.PATTERN);
        assertThat(schema.getMinLength()).isEqualTo(1);
        assertThat(schema.getMaxLength()).isEqualTo(ModelProfileId.MAX_LENGTH);
    }
}
