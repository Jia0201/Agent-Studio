package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialMemoryProjection;
import io.agentstudio.platform.execution.OfficialMemoryProjectionTest;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.util.*;

class FixedMemoryDefinitionTest {
    SkillPackagesApiTest fixture;
    ConfigurationStore store;
    ObjectNode definition;
    JsonNode application;

    @BeforeEach
    void setup() throws Exception {
        fixture = new SkillPackagesApiTest();
        fixture.setup();
        store =
                new ConfigurationStore(fixture.db.source)
                        .freezeWith(new ExecutionResources(fixture.resources)::freezeDefinition);
        definition = (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.path("members").get(0);
        member.put("systemPrompt", "Use authorized reference memory when needed.");
        member.putObject("model").put("id", "controlled").put("revision", "1");
        application = store.save(fixture.actor.principal(), null, null, "create", definition);
    }

    @AfterEach
    void close() throws Exception {
        fixture.db.read(
                c -> {
                    c.createStatement().execute("SHUTDOWN");
                    return null;
                });
    }

    JsonNode memory(String text, String applicationId, String member) throws Exception {
        return fixture.resources.agentResource(
                fixture.actor,
                node(
                        Map.of(
                                "type",
                                "memory",
                                "name",
                                "Reference",
                                "manifest",
                                Map.of(
                                        "applicationId",
                                        applicationId,
                                        "memberKey",
                                        member,
                                        "text",
                                        text))));
    }

    ObjectNode selected(JsonNode memory) {
        var copy = definition.deepCopy();
        String key = copy.at("/members/0/key").asText();
        var p =
                copy.putObject("presentation")
                        .put("versionId", UUID.randomUUID().toString())
                        .put("kind", "single")
                        .put("templateKey", "single")
                        .put("goal", "");
        p.putObject("members")
                .putObject(key)
                .put("role", "assistant")
                .put("memoryWrite", "off")
                .putArray("memoryResourceIds")
                .add(memory.path("id").asText());
        return copy;
    }

    DefinitionCompiler compiler(boolean enabled) {
        var config = ConfigurationStore.JSON.createObjectNode();
        config.putArray("vaultIds");
        config.putArray("models")
                .addObject()
                .put("id", "controlled")
                .put("revision", "1")
                .put("tenantId", fixture.actor.tenantId())
                .put("workspaceId", fixture.actor.spaceId())
                .put("userId", fixture.actor.userId())
                .putObject("configuration")
                .put("modelName", "controlled")
                .put("baseUrl", "https://models.example/v1")
                .put("credentialRef", "FIXTURE");
        return new DefinitionCompiler(config, fixture.resources).fixedMemory(enabled);
    }

    @Test
    void configurationPinsReferenceRevisionAndCompilerHasNoOfficialStoreIdentity()
            throws Exception {
        var memory =
                memory(
                        "Version one",
                        application.path("id").asText(),
                        definition.at("/members/0/key").asText());
        var saved =
                store.save(
                        fixture.actor.principal(),
                        application.path("id").asText(),
                        1L,
                        "select",
                        selected(memory));
        assertEquals("1", saved.at("/definition/members/0/memoryBindings/0/revision").asText());
        var update = new RuntimeResourcesApi(fixture.resources);
        var manifest = memory.path("manifest").deepCopy();
        ((ObjectNode) manifest).put("text", "Version two");
        var body = ConfigurationStore.JSON.createObjectNode().put("expectedRevision", 1);
        body.set("manifest", manifest);
        assertEquals(
                2,
                update.update(fixture.actor, memory.path("id").asText(), body)
                        .path("revision")
                        .asLong());
        var old = compiler(true).compile(fixture.actor.principal(), saved);
        assertEquals("Version one", old.at("/_studioMemorySnapshot/items/0/text").asText());
        assertFalse(old.has("defaultMemoryStoreIds"));
        var next =
                store.save(
                        fixture.actor.principal(),
                        application.path("id").asText(),
                        2L,
                        "select-new",
                        selected(memory));
        assertEquals("2", next.at("/definition/members/0/memoryBindings/0/revision").asText());
        assertEquals(
                "Version two",
                compiler(true)
                        .compile(fixture.actor.principal(), next)
                        .at("/_studioMemorySnapshot/items/0/text")
                        .asText());
        assertEquals(old, compiler(true).compile(fixture.actor.principal(), saved));
        var enabled = new HashSet<String>();
        for (var tool : old.at("/tools/0/configs"))
            if (tool.path("enabled").asBoolean()) enabled.add(tool.path("name").asText());
        assertEquals(Set.of("memory_store_list", "memory_store_read"), enabled);
        assertEquals(
                "MEMORY_RESOURCE_INTEGRATION_PENDING",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> compiler(false).compile(fixture.actor.principal(), saved))
                        .getMessage());
    }

    @Test
    void memoryCannotBeRetargetedToAnotherMemberOrApplication() throws Exception {
        var other = store.save(fixture.actor.principal(), null, null, "other-app", definition);
        var wrong =
                memory(
                        "Other application",
                        other.path("id").asText(),
                        definition.at("/members/0/key").asText());
        var saved =
                store.save(
                        fixture.actor.principal(),
                        application.path("id").asText(),
                        1L,
                        "wrong-app",
                        selected(wrong));
        assertEquals(
                "MEMORY_APPLICATION_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> compiler(true).compile(fixture.actor.principal(), saved))
                        .getMessage());
        var wrongMember = memory("Other member", application.path("id").asText(), "other");
        assertEquals(
                "MEMORY_MEMBER_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        store.save(
                                                fixture.actor.principal(),
                                                application.path("id").asText(),
                                                2L,
                                                "wrong-member",
                                                selected(wrongMember)))
                        .getMessage());
        var changed = (ObjectNode) wrong.path("manifest").deepCopy();
        changed.put("applicationId", application.path("id").asText());
        var body = ConfigurationStore.JSON.createObjectNode().put("expectedRevision", 1);
        body.set("manifest", changed);
        assertEquals(
                "MEMORY_BINDING_IMMUTABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        new RuntimeResourcesApi(fixture.resources)
                                                .update(
                                                        fixture.actor,
                                                        wrong.path("id").asText(),
                                                        body))
                        .getMessage());
    }

    @Test
    void suppliedPinsCannotForgeTextOrReadAnotherOwnersMemory() throws Exception {
        var memory =
                memory(
                        "Private reference",
                        application.path("id").asText(),
                        definition.at("/members/0/key").asText());
        var selected = selected(memory);
        var member = (ObjectNode) selected.path("members").get(0);
        member.putArray("memoryBindings")
                .addObject()
                .put("id", memory.path("id").asText())
                .put("revision", "1")
                .put("contentSha256", "0".repeat(64));
        assertEquals(
                "MEMORY_CONTENT_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        store.save(
                                                fixture.actor.principal(),
                                                application.path("id").asText(),
                                                1L,
                                                "forged",
                                                selected))
                        .getMessage());
        var owner = fixture.actor;
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_res_item_view SET owner_id=? WHERE id=?",
                            UUID.randomUUID().toString(),
                            memory.path("id").asText());
                    return null;
                });
        assertEquals(
                "RESOURCE_NOT_FOUND",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        store.save(
                                                owner.principal(),
                                                application.path("id").asText(),
                                                1L,
                                                "wrong-owner",
                                                selected(memory)))
                        .getMessage());
    }

    @Test
    void grantedPreparationUsesOwnerSnapshotButCreatesSeparateConsumerMounts() throws Exception {
        var memory =
                memory(
                        "Fixed owner reference",
                        application.path("id").asText(),
                        definition.at("/members/0/key").asText());
        var saved =
                store.save(
                        fixture.actor.principal(),
                        application.path("id").asText(),
                        1L,
                        "grant-memory",
                        selected(memory));
        var cp = new OfficialMemoryProjectionTest();
        cp.setup();
        try {
            var official =
                    new OfficialServiceClient(
                                    java.net.URI.create(
                                            "http://127.0.0.1:"
                                                    + cp.upstream.getAddress().getPort()),
                                    "controlled")
                            .dynamicScopes("official");
            var links =
                    new ExecutionLinks(fixture.db.source, store, compiler(true), official)
                            .memoryProjection(
                                    new OfficialMemoryProjection(fixture.db.source, official));
            var owner = fixture.actor.principal();
            var a =
                    new WorkspacePrincipal(
                            owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
            var b =
                    new WorkspacePrincipal(
                            owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
            var first = links.prepareGrantedConfiguration(owner, a, saved);
            var second = links.prepareGrantedConfiguration(owner, b, saved);
            assertNotEquals(first.path("officialAgentId"), second.path("officialAgentId"));
            assertEquals(2, cp.creates.get());
            assertEquals(2, cp.writes.get());
            var left = cp.agents.get(first.path("officialAgentId").asText()).path("definition");
            var right = cp.agents.get(second.path("officialAgentId").asText()).path("definition");
            assertNotEquals(
                    left.path("defaultMemoryStoreIds"), right.path("defaultMemoryStoreIds"));
            assertFalse(left.has(FixedMemoryDefinition.SNAPSHOT));
            assertFalse(left.toString().contains("Fixed owner reference"));
            assertEquals(first, links.prepareGrantedConfiguration(owner, a, saved));
            assertEquals(2, cp.creates.get());
            assertEquals(2, cp.documents.size());
            for (var doc : cp.documents.values())
                assertEquals("Fixed owner reference", doc.path("content").asText());
        } finally {
            cp.cleanup();
        }
    }
}
