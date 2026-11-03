package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

/** Versioned wire validation only. Authentication and ownership checks belong to services. */
public final class ContractValidator {
    private final Schema schema;

    public ContractValidator(String resource) {
        if (!resource.matches("[a-z0-9.-]+\\.schema\\.json")) throw new IllegalArgumentException("Invalid schema name");
        try (var stream = getClass().getResourceAsStream("/schemas/" + resource)) {
            if (stream == null) throw new IllegalArgumentException("Unknown schema");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(stream);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot load schema", e);
        }
    }

    public boolean valid(JsonNode value) { return value != null && schema.validate(value).isEmpty(); }
}
