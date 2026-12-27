package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class ExecutionModelPinTest {
    private static final String URL = "http://127.0.0.1:18107/v1";
    private final AgentApplicationsApiTest fixture = new AgentApplicationsApiTest();
    private ObjectNode pin;
    private ExecutionResources execution;
    private String providerId;
    private String credentialId;

    @BeforeEach
    void setUp() throws Exception {
        fixture.setup();
        execution = new ExecutionResources(new Resources(
                fixture.db, new byte[32], Set.of(URL), Set.of(), SessionMode.EXECUTION));
        pin = createModel("fixture");
        providerId = pin.at("/dependencies/provider/id").asText();
        credentialId = pin.at("/dependencies/credential/id").asText();
    }

    private ObjectNode createModel(String name) throws Exception {
        var connection = node(fixture.resources.customConnection(fixture.actor, node(Map.of(
                "name", name, "protocol", "openai", "baseUrl", URL,
                "credentialAlias", "Test", "apiKey", UUID.randomUUID().toString()))));
        String provider = connection.path("providerId").asText();
        String credential = connection.path("credentialId").asText();
        var model = JSON.createObjectNode().put("id", deploy(name, provider, credential)).put("revision", "1");
        var dependencies = model.putObject("dependencies");
        dependencies.putObject("provider").put("id", provider).put("revision", "1");
        dependencies.putObject("credential").put("id", credential).put("revision", "1");
        return model;
    }

    private String deploy(String name, String provider, String credential) throws Exception {
        return fixture.resources.deployment(fixture.actor, null, node(Map.of(
                "name", name, "model", name + "-model",
                "providerId", provider, "credentialId", credential,
                "capabilities", Map.of("operations", List.of("chat"), "parameters", List.of("temperature")),
                "parameters", Map.of("temperature", 0)))).path("id").asText();
    }

    @Test
    void contextWindowFollowsDeploymentRevisionAndCanBeCleared() throws Exception {
        var owner = fixture.actor.principal();
        String id = pin.path("id").asText();
        var original = execution.model(owner, pin);
        assertFalse(original.has("contextWindow"));
        var config = JSON.createObjectNode().put("name", "fixture").put("model", "fixture-model")
                .put("providerId", providerId).put("credentialId", credentialId).put("contextWindow", 131072);
        config.putObject("capabilities").putArray("operations").add("chat");
        fixture.resources.deployment(fixture.actor, id, config);
        assertEquals(131072, execution.model(owner, pin.deepCopy().put("revision", "2"))
                .path("contextWindow").asInt());
        assertEquals(original, execution.model(owner, pin));
        config.remove("contextWindow");
        fixture.resources.deployment(fixture.actor, id, config);
        assertFalse(execution.model(owner, pin.deepCopy().put("revision", "3")).has("contextWindow"));
        assertEquals(131072, execution.model(owner, pin.deepCopy().put("revision", "2")).path("contextWindow").asInt());
    }

    @Test
    void modelEditorsPreserveOrExplicitlyClearWindowMetadata() throws Exception {
        var created = fixture.resources.createModel(fixture.actor, node(Map.of(
                "name", "custom", "model", "chat-large", "protocol", "openai", "baseUrl", URL,
                "apiKey", UUID.randomUUID().toString(), "contextWindow", 131072,
                "capabilities", Map.of("operations", List.of("chat")))));
        String id = created.path("id").asText();
        assertEquals(131072, created.at("/config/contextWindow").asInt());
        assertEquals(131072, fixture.resources.updateModel(fixture.actor, id, node(Map.of("name", "renamed")))
                .at("/config/contextWindow").asInt());
        var route = JSON.createObjectNode().put("adapter", "openai").put("addressMode", "inherit")
                .put("timeoutMs", 60000);
        var edit = JSON.createObjectNode().put("contextWindow", 131072);
        edit.putObject("endpointConfig").set("chat", route);
        fixture.resources.updateModel(fixture.actor, id, edit);
        edit.remove("contextWindow");
        route.put("timeoutMs", 45000);
        assertEquals(131072, fixture.resources.updateModel(fixture.actor, id, edit)
                .at("/config/contextWindow").asInt());
        assertThrows(Failure.class, () -> fixture.resources.updateModel(
                fixture.actor, id, node(Map.of("contextWindow", 0))));
        assertFalse(fixture.resources.updateModel(fixture.actor, id, JSON.createObjectNode().putNull("contextWindow"))
                .path("config").has("contextWindow"));
        fixture.resources.updateModel(fixture.actor, id, node(Map.of("contextWindow", 8192)));
        assertFalse(fixture.resources.updateModel(fixture.actor, id, node(Map.of("model", "different")))
                .path("config").has("contextWindow"));
    }

    @Test
    void sharedPiOverridesMustFitEveryCurrentMemberWindow() throws Exception {
        var owner = fixture.actor.principal();
        var definition = JSON.createObjectNode().put("runtime", "pi");
        var budget = definition.putObject("execution").putObject("piCompaction")
                .put("reserveTokens", 70000).put("keepRecentTokens", 20000);
        var members = definition.putArray("members");
        fixture.resources.updateModel(fixture.actor, pin.path("id").asText(), node(Map.of("contextWindow", 131072)));
        members.addObject().put("key", "main").set("model", pin.deepCopy().put("revision", "2"));
        execution.freezeDefinition(owner, definition);
        var child = createModel("child");
        members.addObject().put("key", "child").set("model", child);
        assertEquals("NATIVE_COMPACTION_INVALID", assertThrows(Failure.class,
                () -> execution.freezeDefinition(owner, definition)).getMessage());
        fixture.resources.updateModel(fixture.actor, child.path("id").asText(), node(Map.of("contextWindow", 8192)));
        child.put("revision", "2");
        budget.put("reserveTokens", 4096).put("keepRecentTokens", 4096);
        assertEquals("NATIVE_COMPACTION_INVALID", assertThrows(Failure.class,
                () -> execution.freezeDefinition(owner, definition)).getMessage());
        budget.put("keepRecentTokens", 4095);
        execution.freezeDefinition(owner, definition);
    }

    @Test
    void skillBuilderReusesOnlyTheAuthorizedModelPinForThisTurn() throws Exception {
        var owner = fixture.actor.principal();
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        var id = pin.path("id").asText();
        var selected = execution.builderModel(fixture.actor, id);
        assertEquals(pin, selected.reference(owner));
        assertEquals(execution.model(owner, pin), selected.resolve(owner, pin));
        var changed = selected.reference(owner).put("revision", "2");
        assertThrows(Failure.class, () -> selected.resolve(owner, changed));
        assertThrows(Failure.class, () -> selected.reference(other));
        assertThrows(Failure.class, () -> selected.resolve(other, pin));
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("revoke", true)));
        assertEquals("BUILDER_MODEL_UNAVAILABLE", assertThrows(Failure.class,
                () -> execution.builderModel(fixture.actor, id)).getMessage());
    }

    @Test
    void cachedConnectionsAreCheckedTogetherInTheOwnersScopeBeforeDispatch() throws Exception {
        var owner = fixture.actor.principal();
        var definition = JSON.createObjectNode();
        var members = definition.putArray("members");
        members.addObject().set("model", pin);
        members.addObject().set("model", pin.deepCopy());
        var roles = definition.putObject("execution").putObject("modelRoles");
        roles.set("decisionPin", pin);
        var orchestration = createModel("orchestration");
        roles.set("orchestrationPin", orchestration);
        try (var timing = JdbcTiming.begin()) {
            execution.requireModelConnections(owner, definition);
            assertEquals(1, timing.statements());
        }
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        assertEquals("MODEL_DEPLOYMENT_UNAVAILABLE", assertThrows(Failure.class,
                () -> execution.requireModelConnections(other, definition)).getMessage());
        fixture.resources.delete(fixture.actor, "deployment", orchestration.path("id").asText());
        // Deleting an obsolete role model cannot block a member deployment.
        execution.requireModelConnections(owner, definition);
        fixture.resources.delete(fixture.actor, "provider", providerId);
        assertEquals("MODEL_DEPLOYMENT_UNAVAILABLE", assertThrows(Failure.class,
                () -> execution.requireModelConnections(owner, definition)).getMessage());
    }

    @Test
    void sharesDependencyReadsOnlyWithinOneFreeze() throws Exception {
        var owner = fixture.actor.principal();
        var definition = JSON.createObjectNode().put("runtime", "google-adk");
        var roles = definition.putObject("execution").putObject("modelRoles")
                .put("decisionType", "llm")
                .put("decisionDeploymentId", deploy("decision", providerId, credentialId))
                .put("orchestrationDeploymentId", deploy("orchestration", providerId, credentialId));
        definition.putArray("members").addObject().put("key", "main").set("model", pin);
        try (var timing = JdbcTiming.begin()) {
            var result = execution.freezeDefinition(owner, definition);
            assertFalse(result.path("execution").has("modelRoles"));
            assertEquals(pin.get("dependencies"), result.at("/members/0/model/dependencies"));
            // Actor, deployment rows and values, then both dependency kinds' rows and values.
            assertEquals(5, timing.statements());
        }
        var other = fixture.resources.credential(fixture.actor, null, node(Map.of(
                "providerId", providerId, "alias", "Secondary", "secret", UUID.randomUUID().toString())));
        String otherId = other.path("id").asText();
        var alternate = deploy("alternate", providerId, otherId);
        definition.withArray("members").addObject().put("key", "worker")
                .putObject("model").put("id", alternate).put("revision", "1");
        var updated = execution.freezeDefinition(owner, definition);
        assertEquals(otherId, updated.at("/members/1/model/dependencies/credential/id").asText());
        assertEquals(credentialId, updated.at("/members/0/model/dependencies/credential/id").asText());
        fixture.resources.credential(fixture.actor, otherId, node(Map.of("revoke", true)));
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE",
                assertThrows(Failure.class, () -> execution.freezeDefinition(owner, definition)).getMessage());
    }

    @Test
    void batchesFromOneSharedModelThroughSixteenMembersIgnoringRetiredRoles() throws Exception {
        var owner = fixture.actor.principal();
        var definition = JSON.createObjectNode().put("runtime", "google-adk");
        var roles = definition.putObject("execution").putObject("modelRoles")
                .put("decisionType", "llm")
                .put("decisionDeploymentId", pin.path("id").asText())
                .put("orchestrationDeploymentId", pin.path("id").asText());
        var members = definition.putArray("members");
        members.addObject().put("key", "member0").set("model", pin);
        try (var timing = JdbcTiming.begin()) {
            assertEquals(pin, execution.freezeDefinition(owner, definition).at("/members/0/model"));
            assertEquals(5, timing.statements());
        }
        pin.put("revision", "2");
        assertEquals("MODEL_DEPLOYMENT_REVISION_CHANGED",
                assertThrows(Failure.class, () -> execution.freezeDefinition(owner, definition)).getMessage());
        pin.put("revision", "1");
        var decision = createModel("decision");
        var orchestration = createModel("orchestration");
        roles.put("decisionDeploymentId", decision.path("id").asText());
        roles.put("orchestrationDeploymentId", orchestration.path("id").asText());
        for (int i = 1; i < 16; i++)
            members.addObject().put("key", "member" + i).set("model", createModel("model" + i));
        try (var timing = JdbcTiming.begin()) {
            var result = execution.freezeDefinition(owner, definition);
            assertFalse(result.path("execution").has("modelRoles"));
            assertEquals(members, result.path("members"));
            assertEquals(5, timing.statements());
        }
    }

    @Test
    void requiresExactKindAndOwnerScopeAndExcludesDeletedResources() throws Exception {
        var owner = fixture.actor;
        var valid = new Resources.ResourceKey("deployment", pin.path("id").asText());
        var keys = Set.of(valid, new Resources.ResourceKey("provider", credentialId),
                new Resources.ResourceKey("credential", providerId));
        fixture.db.read(c -> {
            assertEquals(Set.of(valid), fixture.resources.currentOwned(c, owner, keys).keySet());
            for (int i = 0; i < 3; i++) {
                var other = new Accounts.Actor(i == 0 ? "other" : owner.userId(),
                        i == 1 ? "other" : owner.spaceId(), i == 2 ? "other" : owner.tenantId(),
                        owner.role(), owner.tenantRole(), owner.platformAdmin(), owner.sessionHash(),
                        owner.displayName(), owner.phone(), owner.workspaceName());
                assertEquals(Map.of(), fixture.resources.currentOwned(c, other, keys));
            }
            return null;
        });
        fixture.resources.delete(owner, "deployment", valid.id());
        var missing = fixture.db.read(c -> fixture.resources.currentOwned(c, owner, keys));
        assertEquals(Map.of(), missing);
    }

    @Test
    void fetchesHistoricalDependenciesOnlyWhenRevisionsDiffer() throws Exception {
        // One actor query plus resource and value-node reads for deployment, provider and credential.
        assertPinned(7);
        fixture.resources.credential(fixture.actor, credentialId,
                node(Map.of("secret", UUID.randomUUID().toString())));
        assertPinned(9);
        fixture.resources.provider(fixture.actor, providerId,
                node(Map.of("name", "Renamed", "protocol", "openai", "baseUrl", URL)));
        assertPinned(11);
        ((ObjectNode) pin.at("/dependencies/credential")).put("revision", "2");
        assertPinned(9);
    }

    private void assertPinned(int statements) throws Exception {
        try (var timing = JdbcTiming.begin()) {
            var result = execution.model(fixture.actor.principal(), pin);
            for (String kind : List.of("provider", "credential")) {
                assertEquals(pin.at("/dependencies/" + kind + "/revision").asText(),
                        result.at("/source/" + kind + "Revision").asText());
            }
            assertEquals(statements, timing.statements());
        }
    }

    private String saveModel() throws Exception {
        var owner = fixture.actor.principal();
        var encoded = JSON.writeValueAsString(execution.model(owner, pin));
        var id = ConfigurationStore.hash(encoded);
        var saved = JSON.createObjectNode().put("id", UUID.randomUUID().toString())
                .put("revision", 1).put("contentSha256", ConfigurationStore.hash("{}"));
        new CompiledSnapshots(fixture.db).save(owner, saved, ConfigurationStore.hash("lookup-" + id),
                "{}", Map.of(id, encoded));
        return id;
    }

    @Test
    void fingerprintResolutionChecksMembershipAndEndpointBeforeDecryption() throws Exception {
        String id = saveModel();
        try (var timing = JdbcTiming.begin()) {
            assertFalse(execution.credentialByFingerprint(id).isBlank());
            assertEquals(1, timing.statements());
        }
        var restricted = new ExecutionResources(new Resources(fixture.db, new byte[32],
                Set.of(URL), Set.of("https://example.org")));
        assertEquals("MODEL_ORIGIN_NOT_ALLOWED", assertThrows(Failure.class,
                () -> restricted.credentialByFingerprint(id)).getMessage());
        fixture.db.tx(c -> Jdbc.update(c,
                "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=? AND space_id=?",
                fixture.actor.userId(), fixture.actor.spaceId()));
        assertEquals("WORKSPACE_FORBIDDEN", assertThrows(Failure.class,
                () -> execution.credentialByFingerprint(id)).getMessage());
    }

    @Test
    void fingerprintResolutionRejectsWrongOwnerAndMissingVersionWithoutFallback() throws Exception {
        String id = saveModel();
        fixture.db.tx(c -> Jdbc.update(c,
                "UPDATE studio_model_pin SET credential_revision=? WHERE fingerprint=?", 2L, id));
        assertEquals(404, assertThrows(Failure.class, () -> execution.credentialByFingerprint(id)).status);
        fixture.db.tx(c -> Jdbc.update(c,
                "UPDATE studio_model_pin SET credential_revision=?,user_id=? WHERE fingerprint=?",
                1L, UUID.randomUUID().toString(), id));
        assertEquals(404, assertThrows(Failure.class, () -> execution.credentialByFingerprint(id)).status);
    }

    @Test
    void modelVersionBatchSharesUnchangedRowsOnlyForTheAuthorisedOwner() throws Exception {
        var owner = fixture.actor;
        var source = execution.model(owner.principal(), pin).path("source");
        fixture.db.read(c -> {
            var batch = fixture.resources.modelVersions(c, owner, source, true);
            assertEquals(3, batch.fixed().size());
            for (var kind : List.of("provider", "credential")) {
                var key = new Resources.ResourceKey(kind, source.path(kind + "Id").asText());
                assertSame(batch.fixed().get(key), batch.current().get(key));
            }
            for (int i = 0; i < 3; i++) {
                var other = new Accounts.Actor(i == 0 ? "other" : owner.userId(),
                        i == 1 ? "other" : owner.spaceId(), i == 2 ? "other" : owner.tenantId(),
                        owner.role(), owner.tenantRole(), owner.platformAdmin(), owner.sessionHash(),
                        owner.displayName(), owner.phone(), owner.workspaceName());
                var outside = fixture.resources.modelVersions(c, other, source, true);
                assertTrue(outside.fixed().isEmpty());
                assertTrue(outside.current().isEmpty());
            }
            return null;
        });
    }

    @Test
    void issuesOnlyThePinnedCredentialWithOneScopedBatchAndRechecksRevocation() throws Exception {
        var model = execution.model(fixture.actor.principal(), pin);
        String original;
        try (var timing = JdbcTiming.begin()) {
            original = execution.credential(model);
            assertFalse(original.isBlank());
            // Membership, all requested resource versions, then their value nodes.
            assertEquals(3, timing.statements());
        }
        fixture.resources.credential(fixture.actor, credentialId,
                node(Map.of("secret", UUID.randomUUID().toString())));
        fixture.resources.provider(fixture.actor, providerId,
                node(Map.of("name", "Updated", "protocol", "openai", "baseUrl", URL)));
        try (var timing = JdbcTiming.begin()) {
            assertTrue(original.equals(execution.credential(model)));
            assertEquals(3, timing.statements());
        }
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("revoke", true)));
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE",
                assertThrows(Failure.class, () -> execution.credential(model)).getMessage());
    }

    @Test
    void credentialBatchRequiresTheExactBindingAndBothVersions() throws Exception {
        var model = execution.model(fixture.actor.principal(), pin);
        var source = (ObjectNode) model.path("source");
        source.put("providerId", credentialId);
        assertEquals("MODEL_PIN_SCOPE_MISMATCH",
                assertThrows(Failure.class, () -> execution.credential(model)).getMessage());
        source.put("providerId", providerId).put("credentialRevision", 2L);
        assertEquals("RESOURCE_NOT_FOUND",
                assertThrows(Failure.class, () -> execution.credential(model)).getMessage());
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("enabled", false)));
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("enabled", true)));
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE",
                assertThrows(Failure.class, () -> execution.credential(model)).getMessage());
        source.put("credentialRevision", 1L);
        fixture.resources.delete(fixture.actor, "provider", providerId);
        assertEquals("RESOURCE_NOT_FOUND",
                assertThrows(Failure.class, () -> execution.credential(model)).getMessage());
    }

    @Test
    void aDisabledPinnedCredentialStaysBlockedAfterReactivation() throws Exception {
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("enabled", false)));
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("enabled", true)));
        ((ObjectNode) pin.at("/dependencies/credential")).put("revision", "2");
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE", assertThrows(Failure.class,
                () -> execution.model(fixture.actor.principal(), pin)).getMessage());
    }

    @Test
    void matchingRevisionsDoNotBypassIdentityOrAvailabilityChecks() throws Exception {
        var owner = fixture.actor.principal();
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        assertEquals(403, assertThrows(Failure.class, () -> execution.model(other, pin)).status);
        var forged = pin.deepCopy();
        ((ObjectNode) forged.at("/dependencies/provider")).put("id", credentialId);
        assertEquals("MODEL_DEPENDENCY_MISMATCH",
                assertThrows(Failure.class, () -> execution.model(owner, forged)).getMessage());
        fixture.resources.credential(fixture.actor, credentialId, node(Map.of("revoke", true)));
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE",
                assertThrows(Failure.class, () -> execution.model(owner, pin)).getMessage());
        fixture.resources.delete(fixture.actor, "provider", providerId);
        assertEquals("RESOURCE_NOT_FOUND",
                assertThrows(Failure.class, () -> execution.model(owner, pin)).getMessage());
    }
}
