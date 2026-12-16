package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.HashSet;

/** Fixed reference data only. Runtime memory remains owned by the official execution service. */
public final class FixedMemoryDefinition {
    private FixedMemoryDefinition() {}

    public static final String SNAPSHOT = "_studioMemorySnapshot";
    private static final ContractValidator SNAPSHOT_CONTRACT =
            new ContractValidator("memory-snapshot.v1.schema.json");
    static final String FILE = "studio/fixed-memory.json";

    static JsonNode bindings(
            ExecutionResources resources,
            WorkspacePrincipal principal,
            JsonNode definition,
            JsonNode member)
            throws Exception {
        var options =
                definition.path("presentation").path("members").path(member.path("key").asText());
        var selected = options.path("memoryResourceIds");
        var explicit = member.path("memoryBindings");
        var result = ConfigurationStore.JSON.createArrayNode();
        var seen = new HashSet<String>();
        if (!explicit.isMissingNode()) {
            for (var pin : explicit) {
                var resource = resources.resource(principal, "agent-resource", pin);
                checkResource(resource, member.path("key").asText());
                if (!seen.add(resource.path("id").asText()))
                    throw fail(400, "DUPLICATE_MEMORY_BINDING");
                String hash = ConfigurationStore.hash(resource.at("/manifest/text").asText());
                if (!hash.equals(pin.path("contentSha256").asText()))
                    throw fail(409, "MEMORY_CONTENT_MISMATCH");
                result.add(pin.deepCopy());
            }
            if (!selected.isEmpty()) {
                var ids = new HashSet<String>();
                for (var id : selected) ids.add(id.asText());
                if (!ids.equals(seen)) throw fail(400, "MEMORY_BINDINGS_MISMATCH");
            }
        } else
            for (var id : selected) {
                var resource = resources.currentResource(principal, "agent-resource", id.asText());
                checkResource(resource, member.path("key").asText());
                if (!seen.add(resource.path("id").asText()))
                    throw fail(400, "DUPLICATE_MEMORY_BINDING");
                result.addObject()
                        .put("id", resource.path("id").asText())
                        .put("revision", resource.path("revision").asText())
                        .put(
                                "contentSha256",
                                ConfigurationStore.hash(resource.at("/manifest/text").asText()));
            }
        return result;
    }

    static void checkResource(JsonNode resource, String member) throws Exception {
        ObjectNode body = resource.deepCopy();
        Resources.strip(body);
        if (!Passwords.digest(json(body)).equals(resource.path("contentHash").asText()))
            throw fail(409, "MEMORY_RESOURCE_HASH_MISMATCH");
        if (!resource.path("type").asText().equals("memory"))
            throw fail(400, "RESOURCE_TYPE_MISMATCH");
        var manifest = resource.path("manifest");
        if (!member.equals(manifest.path("memberKey").asText()))
            throw fail(403, "MEMORY_MEMBER_MISMATCH");
        if (!manifest.path("text").isTextual() || manifest.path("text").asText().length() > 50000)
            throw fail(409, "MEMORY_CONTENT_INVALID");
    }

    public static ObjectNode snapshot(
            ExecutionResources resources,
            WorkspacePrincipal principal,
            JsonNode saved,
            JsonNode member)
            throws Exception {
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "studio-memory-snapshot/1")
                        .put("memberKey", member.path("key").asText());
        var items = result.putArray("items");
        var seen = new HashSet<String>();
        for (var pin : member.path("memoryBindings")) {
            var resource = resources.resource(principal, "agent-resource", pin);
            checkResource(resource, member.path("key").asText());
            if (!seen.add(resource.path("id").asText()))
                throw fail(400, "DUPLICATE_MEMORY_BINDING");
            if (!saved.path("id").asText().equals(resource.at("/manifest/applicationId").asText()))
                throw fail(403, "MEMORY_APPLICATION_MISMATCH");
            String text = resource.at("/manifest/text").asText();
            String hash = ConfigurationStore.hash(text);
            if (!hash.equals(pin.path("contentSha256").asText()))
                throw fail(409, "MEMORY_CONTENT_MISMATCH");
            items.addObject()
                    .put("resourceId", resource.path("id").asText())
                    .put("revision", resource.path("revision").asText())
                    .put("contentSha256", hash)
                    .put("text", text);
        }
        if (!SNAPSHOT_CONTRACT.valid(result))
            throw fail(422, "INVALID_MEMORY_SNAPSHOT");
        return result;
    }
}
