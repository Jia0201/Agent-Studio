package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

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
        assertEquals("MODEL_DEPLOYMENT_UNAVAILABLE", assertThrows(Failure.class,
                () -> execution.requireModelConnections(owner, definition)).getMessage());
        roles.remove("orchestrationPin");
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
            for (String path : List.of("/execution/modelRoles/decisionPin",
                    "/execution/modelRoles/orchestrationPin", "/members/0/model")) {
                assertEquals(pin.get("dependencies"), result.at(path + "/dependencies"));
            }
            // Actor, deployment rows and values, then both dependency kinds' rows and values.
            assertEquals(5, timing.statements());
        }
        var other = fixture.resources.credential(fixture.actor, null, node(Map.of(
                "providerId", providerId, "alias", "Secondary", "secret", UUID.randomUUID().toString())));
        String otherId = other.path("id").asText();
        roles.put("orchestrationDeploymentId", deploy("alternate", providerId, otherId));
        var updated = execution.freezeDefinition(owner, definition);
        assertEquals(otherId, updated.at("/execution/modelRoles/orchestrationPin/dependencies/credential/id").asText());
        assertEquals(credentialId, updated.at("/execution/modelRoles/decisionPin/dependencies/credential/id").asText());
        fixture.resources.credential(fixture.actor, otherId, node(Map.of("revoke", true)));
        // A missing later member must not mask a preceding role error.
        definition.putArray("members").addObject().put("key", "missing").putObject("model").put("id", providerId);
        assertEquals("MODEL_CREDENTIAL_UNAVAILABLE",
                assertThrows(Failure.class, () -> execution.freezeDefinition(owner, definition)).getMessage());
    }

    @Test
    void batchesFromOneSharedModelThroughSixteenMembersAndTwoDistinctRoles() throws Exception {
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
            assertEquals(decision, result.at("/execution/modelRoles/decisionPin"));
            assertEquals(orchestration, result.at("/execution/modelRoles/orchestrationPin"));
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
