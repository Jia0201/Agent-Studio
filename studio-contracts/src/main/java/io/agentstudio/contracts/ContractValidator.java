package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

/** Versioned wire validation only. Authentication and ownership checks belong to services. */
public final class ContractValidator {
    private final Schema schema;

    public ContractValidator(String resource) {
        this(resource, null);
    }

    /** Validate a reusable definition after the platform has resolved its adapter. */
    public ContractValidator(String resource, String definition) {
        if (!resource.matches("[a-z0-9.-]+\\.schema\\.json")) throw new IllegalArgumentException("Invalid schema name");
        if (definition != null && !definition.matches("[A-Za-z][A-Za-z0-9]*"))
            throw new IllegalArgumentException("Invalid schema definition");
        try (var stream = getClass().getResourceAsStream("/schemas/" + resource)) {
            if (stream == null) throw new IllegalArgumentException("Unknown schema");
            var document = new ObjectMapper().readTree(stream);
            if (definition != null) {
                if (!document.path("$defs").has(definition)) throw new IllegalArgumentException("Unknown schema definition");
                var wrapper = new ObjectMapper().createObjectNode();
                wrapper.set("$defs", document.path("$defs"));
                wrapper.put("$ref", "#/$defs/" + definition);
                document = wrapper;
            }
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(document);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot load schema", e);
        }
    }

    public boolean valid(JsonNode value) { return value != null && schema.validate(value).isEmpty(); }
}
