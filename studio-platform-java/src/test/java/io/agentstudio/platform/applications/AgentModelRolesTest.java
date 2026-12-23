package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.execution.DebugSessionHistory;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentModelRolesTest {
    private final AgentApplicationsApiTest fixture = new AgentApplicationsApiTest();
    private Resources resources;
    private JsonNode connection;
    private String executor, decider, personal;
    private UserModelDefaults defaults;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        var url = "http://127.0.0.1:18107/v1";
        resources = new Resources(fixture.db, new byte[32], Set.of(url), Set.of(), SessionMode.EXECUTION);
        fixture.store.freezeWith(new ExecutionResources(resources)::freezeDefinition);
        connection = node(resources.customConnection(fixture.actor, node(Map.of(
                "name", "controlled", "protocol", "openai", "baseUrl", url,
                "credentialAlias", "test", "apiKey", UUID.randomUUID().toString()))));
        executor = deploy("executor");
        decider = deploy("decider");
        personal = deploy("personal");
        defaults = new UserModelDefaults(fixture.db);
        defaults.set(fixture.actor.principal(), personal);
    }

    private String deploy(String name) throws Exception {
        return resources.deployment(fixture.actor, null, node(Map.of(
                "name", name, "model", "local-" + name,
                "providerId", connection.path("providerId").asText(),
                "credentialId", connection.path("credentialId").asText(),
                "capabilities", Map.of("operations", List.of("chat"), "parameters", List.of("temperature")),
                "parameters", Map.of("temperature", 0)))).path("id").asText();
    }

    private ObjectNode creation(String runtime) {
        var creation = JSON.createObjectNode().put("name", "售后").put("kind", "multi")
                .put("systemPrompt", "交付").put("runtime", runtime).put("deploymentId", executor);
        var policy = creation.putObject("execution").put("mode", "plan").put("collaboration", "supervisor")
                .put("timeoutSeconds", 42).put("steps", 20).put("maxTokens", 0);
        policy.putObject("modelRoles").put("decisionType", "llm").put("decisionDeploymentId", decider);
        policy.putArray("members").addObject().put("id", "audit").put("name", "审核")
                .put("role", "检查").put("deploymentId", "");
        return creation;
    }

    private ObjectNode canonical(String runtime) throws Exception {
        var adapter = new LegacyDefinitions(resources);
        return (ObjectNode) adapter.canonical(fixture.actor, "售后", "查物流",
                adapter.initial(creation(runtime)), UUID.randomUUID().toString());
    }

    @Test
    void playgroundUsesFullEditorDefinitionOnFirstSaveAndOnlyPreloadsAfterCommit() throws Exception {
        var api = new AgentApplicationsApi(fixture.store, resources, null);
        var editor = new LegacyDefinitions(resources).initial(creation("google-adk"));
        var request = JSON.createObjectNode().put("name", "编排创建").put("goal", "");
        request.set("definition", editor);
        List<String> committed = new ArrayList<>();
        fixture.store.afterSave((owner, saved) -> {
            var id = saved.get("id").textValue();
            assertDoesNotThrow(() -> assertEquals(saved.get("revision"),
                    fixture.store.get(owner, id, null).get("revision")));
            committed.add(id);
        });
        var saved = api.create(fixture.actor, request, "editor-save");
        assertEquals(2, saved.at("/draft/definition/members").size());
        assertEquals(decider, saved.at("/draft/definition/execution/modelRoles/decisionDeploymentId").asText());
        String id = saved.at("/application/id").asText();
        assertEquals(id, api.create(fixture.actor, request, "editor-save").at("/application/id").asText());
        assertEquals(List.of(id), committed);
        request.put("runtime","pi");
        assertThrows(Failure.class, () -> api.create(fixture.actor, request, "mixed-save"));
        assertEquals(List.of(id), committed);
    }

    @Test
    void playgroundCreateEditAndReplayKeepEverySelectedModelAndThePreviousVersion() throws Exception {
        var api = new AgentApplicationsApi(fixture.store, resources, null);
        var body = creation("google-adk");
        ((ObjectNode) body.path("execution")).put("collaboration", "teams");
        var created = api.create(fixture.actor, body, "playground");
        String id = created.at("/application/id").asText();
        var definition = created.at("/draft/definition").deepCopy();
        var roles = (ObjectNode) definition.at("/execution/modelRoles");
        assertEquals(decider, roles.path("decisionDeploymentId").asText());
        assertEquals(personal, roles.path("orchestrationDeploymentId").asText());
        assertEquals(personal, definition.at("/members/1/deploymentId").asText());
        roles.put("orchestrationDeploymentId", executor);
        ((ObjectNode) definition.at("/members/1")).put("deploymentId", decider);
        var patch = node(Map.of("definition", definition));
        var updated = api.save(fixture.actor, id, 1, patch);
        assertEquals(JSON.readTree(JSON.writeValueAsBytes(updated)),
                JSON.readTree(JSON.writeValueAsBytes(api.save(fixture.actor, id, 1, patch))));
        var saved = fixture.store.get(fixture.actor.principal(), id, 2L);
        assertEquals(saved.at("/definition/presentation/versionId"), updated.at("/draft/versionId"));
        for (long rev : List.of(1L, 2L)) {
            var requested = fixture.store.get(fixture.actor.principal(), id, rev);
            assertEquals(saved, fixture.store.forDebug(fixture.actor.principal(),
                    requested.at("/definition/presentation/versionId").asText()).saved());
        }
        assertEquals(decider, saved.at("/definition/members/1/model/id").asText());
        assertEquals(executor, saved.at("/definition/execution/modelRoles/orchestrationPin/id").asText());
        assertEquals(personal, fixture.store.get(fixture.actor.principal(), id, 1L)
                .at("/definition/execution/modelRoles/orchestrationPin/id").asText());
        var compiler = new DefinitionCompiler(node(Map.of("vaultIds", List.of())), resources)
                .fixedTeams(true).executionStrategies(true).confirmTeamDelegation(true);
        assertEquals("TEAM_DELEGATION_CONFIRMATION_UNSUPPORTED", assertThrows(Failure.class,
                () -> compiler.compile(fixture.actor.principal(), saved)).getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void draftPatchMeasuresAuthenticatedTeamSaveAndReplay(boolean preload)
            throws Exception {
        var api = new AgentApplicationsApi(fixture.store, resources, null);
        var create = creation("google-adk");
        ((ObjectNode) create.get("execution")).put("collaboration", "teams");
        var created = api.create(fixture.actor, create, "measured-team");
        var id = created.at("/application/id").asText();
        var definition = created.at("/draft/definition");
        assertEquals(2, definition.path("members").size());
        assertEquals(executor, definition.at("/members/0/deploymentId").asText());
        assertEquals(decider, definition.at("/execution/modelRoles/decisionDeploymentId").asText());
        assertEquals(personal, definition.at("/execution/modelRoles/orchestrationDeploymentId").asText());
        var body = node(Map.of("definition", definition, "applicationName", "团队修改"));
        var accounts = new Accounts(fixture.db, true);
        var token = Passwords.token();
        long now = System.currentTimeMillis();
        fixture.db.tx(c -> update(c, "INSERT INTO studio_auth_session_view"
                        + " (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                Passwords.digest(token), fixture.actor.userId(), fixture.actor.spaceId(), now + 60000, now));
        if (preload) {
            // Exercise the real post-commit compilation without contacting a runtime catalog or gateway.
            var compiler = new DefinitionCompiler(node(Map.of("vaultIds", List.of())), resources)
                    .fixedTeams(true).executionStrategies(true);
            fixture.store.afterSave((owner, saved) ->
                    assertDoesNotThrow(() -> compiler.compile(owner, saved)));
        }
        for (boolean replay : List.of(false, true)) {
            var exchange = new DraftPatch(id, JSON.writeValueAsBytes(body));
            try (var timing = JdbcTiming.begin()) {
                var response = api.handle(exchange, accounts.authenticate(token));
                assertEquals(200, response.status());
                assertEquals(2, ((JsonNode) response.body()).at("/draft/revision").asInt());
                assertFalse(response.body().toString().contains("agentSavePhases"));
                assertFalse(exchange.getResponseHeaders().containsKey("Server-Timing"));
                var fields = timing.fields();
                assertFalse(fields.contains(id));
                assertFalse(fields.contains(token));
                assertFalse(fields.contains(decider));
                assertFalse(fields.contains("团队修改"));
                var phases = fields.split(" agentSavePhasesUsQWBO=")[1].split(",");
                int total = 0;
                var labels = new ArrayList<String>();
                for (String phase : phases) {
                    String[] parts = phase.split("[:/]");
                    assertEquals(6, parts.length);
                    labels.add(parts[0]);
                    assertTrue(Long.parseLong(parts[1]) >= 0);
                    for (int i = 2; i < 6; i++) total += Integer.parseInt(parts[i]);
                    if ("AUTH".equals(parts[0])) assertEquals("1", parts[2]);
                    if ("FREEZE".equals(parts[0])) {
                        // One actor lookup and two batched reads (deployments, then dependencies).
                        assertArrayEquals(new String[] {"5", "0", "0", "0"}, Arrays.copyOfRange(parts, 2, 6), phase);
                    }
                    if ("PRELOAD".equals(parts[0])) assertEquals(preload, Integer.parseInt(parts[2]) > 0);
                }
                assertEquals(timing.statements(), total);
                assertEquals(replay
                        ? List.of("AUTH", "REQUEST", "API_REPLAY", "RESPONSE")
                        : Arrays.stream(JdbcTiming.SavePhase.values()).map(Enum::name).toList(), labels);
                // The first compilation stores the snapshot in a separate transaction.
                int commits = replay ? 0 : (preload ? 2 : 1);
                assertTrue(fields.contains("dbCommitAttempts=" + commits + " dbRollbackAttempts=0 "), fields);
                System.out.println("teamDraft compile=" + preload + " replay=" + replay + fields);
            }
        }
    }

    private static final class DraftPatch extends HttpExchange {
        private final URI uri;
        private final Headers request = new Headers(), response = new Headers();
        private final InputStream body;

        DraftPatch(String id, byte[] bytes) {
            uri = URI.create("/api/agent-applications/" + id + "/draft");
            body = new ByteArrayInputStream(bytes);
            request.set("If-Match", "1");
            request.set("Content-Type", "application/json");
        }

        public URI getRequestURI() { return uri; }
        public String getRequestMethod() { return "PATCH"; }
        public Headers getRequestHeaders() { return request; }
        public Headers getResponseHeaders() { return response; }
        public InputStream getRequestBody() { return body; }
        public void close() {}
        public com.sun.net.httpserver.HttpContext getHttpContext() { throw new UnsupportedOperationException(); }
        public com.sun.net.httpserver.HttpPrincipal getPrincipal() { throw new UnsupportedOperationException(); }
        public OutputStream getResponseBody() { throw new UnsupportedOperationException(); }
        public void sendResponseHeaders(int status, long length) { throw new UnsupportedOperationException(); }
        public InetSocketAddress getRemoteAddress() { throw new UnsupportedOperationException(); }
        public InetSocketAddress getLocalAddress() { throw new UnsupportedOperationException(); }
        public int getResponseCode() { throw new UnsupportedOperationException(); }
        public String getProtocol() { throw new UnsupportedOperationException(); }
        public Object getAttribute(String key) { throw new UnsupportedOperationException(); }
        public void setAttribute(String key, Object value) { throw new UnsupportedOperationException(); }
        public void setStreams(InputStream in, OutputStream out) { throw new UnsupportedOperationException(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"agentscope", "pi", "google-adk"})
    void freezesEveryRoleAtSaveAndCompilesOnlyScopedPins(String runtime) throws Exception {
        var owner = fixture.actor.principal();
        var definition = canonical(runtime);
        // A caller cannot substitute the entry's deployment as the persisted routing binding.
        ((ObjectNode) definition.at("/execution/modelRoles")).set("decisionPin", definition.at("/members/0/model"));
        var response = fixture.store.save(owner, null, null, "save", definition);
        var saved = fixture.store.get(owner, response.path("id").asText(), 1L);
        var frozen = saved.get("definition");
        assertTrue(RuntimePolicy.gatewayRoles(frozen));
        assertEquals(decider, frozen.at("/execution/modelRoles/decisionPin/id").asText());
        assertEquals(personal, frozen.at("/execution/modelRoles/orchestrationPin/id").asText());
        assertEquals(executor, frozen.at("/members/0/model/id").asText());
        assertEquals(personal, frozen.at("/members/1/model/id").asText());
        assertFalse(new LegacyDefinitions(resources).workbench(fixture.actor, frozen)
                .at("/execution/modelRoles").has("decisionPin"));
        defaults.set(owner, null);
        var compiler = new DefinitionCompiler(node(Map.of("vaultIds", List.of())), resources)
                .fixedTeams(true).executionStrategies(true);
        var compiled = compiler.compile(owner, saved);
        var files = compiled.get("definitionFiles");
        var policy = JSON.readTree(files.get(CompiledTeamDefinition.MODEL_ROLES).asText());
        assertEquals(42000, policy.path("timeoutMs").asInt());
        assertEquals(16, policy.path("steps").asInt());
        assertEquals("plan", policy.path("mode").asText());
        var team = JSON.readTree(files.get(CompiledTeamDefinition.FILE).asText());
        assertEquals(node(List.of("member_audit")), team.at("/members/0/allowTargets"));
        for (var config : compiled.at("/tools/0/configs"))
            if ("agent_spawn".equals(config.path("name").asText())) assertFalse(config.path("enabled").asBoolean());
        assertPin(policy.get("decisionModel"), decider);
        assertPin(policy.get("orchestrationModel"), personal);
        assertPin(compiled.get("model"), executor);
        assertPin(team.at("/members/1/definition/model"), personal);
        assertEquals(compiled, compiler.compile(owner, saved));
    }

    private void assertPin(JsonNode ref, String expected) throws Exception {
        assertTrue(ref.asText().matches("studio:[0-9a-f]{64}"));
        var snapshots = new CompiledSnapshots(fixture.db, resources);
        var pin = JSON.readTree(snapshots.model(ref.asText().substring("studio:".length())));
        assertEquals(expected, pin.at("/source/deploymentId").asText());
        assertFalse(pin.has("studioExecution"));
    }

    @Test
    void plazaHistoryFollowsOnlyVerifiedReleasesOfTheSameDeployment() throws Exception {
        var actor = fixture.actor;
        var owner = actor.principal();
        var publisher = new AgentPublications(fixture.store, resources, (principal, saved) ->
                ((ObjectNode) AgentPublicationsTest.receipt(saved)).put("engine", "agentscope-service-java-2.0.5"));
        var legacy = canonical("agentscope");
        ((ObjectNode) legacy.path("execution")).remove("modelRoles");
        String app = fixture.store.save(owner, null, null, "legacy", legacy).get("id").asText();
        var first = publisher.publish(actor, app, node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)), "first");
        String deployment = first.at("/deployment/id").asText();
        String marker = "origin:plaza:" + first.at("/deployment/releaseId").asText();
        String session = UUID.randomUUID().toString();
        fixture.db.tx(c -> {
            update(c, """
                    INSERT INTO studio_agent_session_view
                        (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,
                         engine,created_at,official_session_id,official_runtime_session_id)
                    VALUES (?,?,?,?,?,1,'agentscope-service-java-2.0.5',?,?,?)
                    """, actor.tenantId(), actor.spaceId(), actor.userId(), session, app,
                    "2026-11-02T00:00:00Z", "official-" + session, "runtime-" + session);
            return update(c, """
                    INSERT INTO studio_agent_delivery_view
                        (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                    VALUES (?,?,?,?,?,?,'acknowledged',NULL)
                    """, actor.tenantId(), actor.spaceId(), actor.userId(), session, marker, ConfigurationStore.hash(marker));
        });
        var links = new ExecutionLinks(fixture.db.source, fixture.store, null, null);
        var history = new DebugSessionHistory(resources, links, Runnable::run);
        var query = Map.of("deploymentId", deployment);
        assertEquals(1, history.page(actor, app, query).path("total").asInt());
        assertEquals(0, history.page(actor, app, Map.of()).path("total").asInt());
        fixture.store.save(owner, app, 1L, "next", legacy);
        publisher.publish(actor, app, node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1)), "second");
        assertFalse(links.plazaSession(owner, session));
        assertEquals(0, history.page(actor, app, query).path("total").asInt());
        fixture.store.save(owner, app, 2L, "roles", canonical("agentscope"));
        assertFalse(links.plazaSession(owner, session)); // unpublished draft
        publisher.publish(actor, app, node(Map.of("expectedRevision", 3, "expectedDeploymentRevision", 2)), "third");
        assertTrue(links.plazaSession(owner, session));
        assertEquals(session, history.page(actor, app, query).at("/items/0/sessionId").asText());
        history.requireSession(actor, app, deployment, session);
        assertThrows(Failure.class, () -> history.requireSession(actor, app, null, session));
        fixture.db.tx(c -> update(c,
                "UPDATE studio_agent_deploy_log SET deployment_id=? WHERE deployment_id=? AND revision=1",
                UUID.randomUUID().toString(), deployment));
        assertFalse(links.plazaSession(owner, session));
        assertEquals(0, history.page(actor, app, query).path("total").asInt());
        assertThrows(Failure.class, () -> history.requireSession(actor, app, deployment, session));
    }

    @Test
    void builderSaveProjectsResolvedChoicesBackWithoutCredentials() throws Exception {
        var owner = fixture.actor.principal();
        var id = UUID.randomUUID().toString();
        var state = AgentBuilderApi.start(id, node(Map.of("builderDeploymentId", executor, "mode", "auto")));
        state.put("revision", 1);
        var draft = (ObjectNode) state.get("draft");
        draft.put("name", "售后").put("runtime", "pi").put("systemPrompt", "交付");
        draft.set("execution", CreationExecution.complete(creation("pi").path("execution")));
        var store = new BuilderStore(fixture.db);
        var lease = store.begin(owner, id, 0, "first", ConfigurationStore.hash(id), "start");
        store.complete(owner, lease, state, false);
        var builder = new AgentBuilderApi(new AgentApplicationsApi(fixture.store, resources, null), null);
        var saved = builder.command(fixture.actor, id, "save", node(Map.of("action", "save", "revision", 1)));
        assertEquals(saved.get("draft"), saved.get("saved"));
        assertEquals(personal, saved.at("/draft/deploymentId").asText());
        assertEquals(personal, saved.at("/draft/execution/members/0/deploymentId").asText());
        assertEquals(personal, saved.at("/draft/execution/modelRoles/orchestrationDeploymentId").asText());
        assertEquals(saved.at("/draft/execution/modelRoles"),
                saved.at("/application/draft/definition/execution/modelRoles"));
        assertFalse(saved.toString().contains("decisionPin"));
        assertFalse(saved.toString().contains(connection.path("credentialId").asText()));
    }

    @Test
    void explicitMissingDecisionDoesNotFallBackToADifferentDeployment() throws Exception {
        var definition = canonical("agentscope");
        ((ObjectNode) definition.at("/execution/modelRoles"))
                .put("decisionDeploymentId", UUID.randomUUID().toString());
        assertEquals("RESOURCE_NOT_FOUND", assertThrows(Failure.class, () ->
                fixture.store.save(fixture.actor.principal(), null, null, "missing", definition)).getMessage());
    }

    @Test
    void missingDefaultAndUnsupportedPoliciesAreNotSilentlyReplaced() throws Exception {
        var owner = fixture.actor.principal();
        defaults.set(owner, null);
        var definition = canonical("pi");
        assertEquals("MODEL_DEFAULT_UNAVAILABLE", assertThrows(Failure.class,
                () -> fixture.store.save(owner, null, null, "no-default", definition)).getMessage());
        var policy = (ObjectNode) definition.get("execution");
        policy.put("maxTokens", 200);
        assertEquals("MODEL_ROLES_TOKEN_BUDGET_UNSUPPORTED", assertThrows(Failure.class,
                () -> RuntimePolicy.validate(definition)).getMessage());
        policy.put("maxTokens", 0).put("leader", "audit");
        assertEquals("MODEL_ROLES_LEADER_UNSUPPORTED", assertThrows(Failure.class,
                () -> RuntimePolicy.validate(definition)).getMessage());
        assertEquals("MODEL_ROLES_REQUIRE_EXECUTION", assertThrows(Failure.class,
                () -> RuntimePolicy.requireRoleGateway(definition, SessionMode.OFF)).getMessage());
    }

    @Test
    void builderUsesOnlyCurrentCatalogueAliasesInBothDirections() throws Exception {
        var catalog = BuilderCatalog.load(resources, fixture.actor);
        var state = AgentBuilderApi.start(UUID.randomUUID().toString(),
                node(Map.of("builderDeploymentId", executor, "mode", "auto")));
        var roles = JSON.createObjectNode().put("decisionType", "llm")
                .put("decisionDeploymentId", catalog.alias("model", decider))
                .put("orchestrationDeploymentId", catalog.alias("model", personal));
        var proposal = node(Map.of("reply", "已配置", "changes", Map.of("execution", Map.of("modelRoles", roles))));
        BuilderProposal.propose(state, catalog, "修改分工", new BuilderRuntime.Result(proposal.toString(), "s", "r"));
        assertEquals(decider, state.at("/draft/execution/modelRoles/decisionDeploymentId").asText());
        var context = BuilderProposal.context(state, catalog, "查看");
        assertFalse(context.contains(decider));
        assertFalse(context.contains(personal));
        assertEquals(roles, JSON.readTree(context).at("/draft/execution/modelRoles"));
        ((ObjectNode) proposal.at("/changes/execution/modelRoles")).put("decisionDeploymentId", "model999");
        assertThrows(Failure.class, () -> BuilderProposal.propose(state, catalog, "错误选择",
                new BuilderRuntime.Result(proposal.toString(), "s", "r")));
    }
}
