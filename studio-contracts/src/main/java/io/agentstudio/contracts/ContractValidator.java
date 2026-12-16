package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

/** Versioned wire validation only. Authentication and ownership checks belong to services. */
public final class ContractValidator {
    private final Schema schema;

    public ContractValidator(String resource) {
        this(resource, null);
    }

    /** Compile a named local definition without losing references to sibling definitions. */
    public ContractValidator(String resource, String definition) {
        if (!resource.matches("[a-z0-9.-]+\\.schema\\.json")) throw new IllegalArgumentException("Invalid schema name");
        try (var stream = getClass().getResourceAsStream("/schemas/" + resource)) {
            if (stream == null) throw new IllegalArgumentException("Unknown schema");
            var registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
            if (definition == null) {
                schema = registry.getSchema(stream);
            } else {
                var mapper = new ObjectMapper();
                var defs = mapper.readTree(stream).path("$defs");
                if (!definition.matches("[A-Za-z0-9_-]+") || !defs.has(definition))
                    throw new IllegalArgumentException("Unknown local schema definition");
                var root = mapper.createObjectNode().put("$ref", "#/$defs/" + definition);
                root.set("$defs", defs);
                schema = registry.getSchema(new ByteArrayInputStream(mapper.writeValueAsBytes(root)));
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot load schema", e);
        }
    }

    public boolean valid(JsonNode value) { return value != null && schema.validate(value).isEmpty(); }
}
