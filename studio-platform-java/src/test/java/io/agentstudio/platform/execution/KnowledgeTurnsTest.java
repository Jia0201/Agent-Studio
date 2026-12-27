package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.KnowledgeAccess;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Real save, compilation, dispatch, broker and run projection. Controlled retrieval and Service. */
class KnowledgeTurnsTest implements KnowledgeAccess {
    private final WorkspacePrincipal owner = new WorkspacePrincipal("tenant-a", "space-a", "user-a");
    private final String base = UUID.randomUUID().toString();
    private final String doc = UUID.randomUUID().toString();
    private final AtomicInteger searches = new AtomicInteger();
    private final AtomicReference<String> previous = new AtomicReference<>();
    private String noMatchQuery;
    private volatile boolean visible = true;

    public ArrayNode catalog(WorkspacePrincipal principal) {
        return JSON.createArrayNode();
    }

    public void require(WorkspacePrincipal principal, JsonNode pins) {
        assertEquals(owner, principal);
        assertEquals(base, pins.at("/0/id").asText());
        assertEquals("1", pins.at("/0/revision").asText());
    }

    public boolean visible(WorkspacePrincipal principal, JsonNode pin, String id, String revision) {
        return visible && owner.equals(principal) && base.equals(pin.path("id").asText())
                && doc.equals(id) && "7".equals(revision);
    }

    public ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query) {
        require(principal, pins);
        searches.incrementAndGet();
        var hits = JSON.createArrayNode();
        if (query.equals(noMatchQuery)) return hits;
        hits.addObject().put("baseId", base).put("documentId", doc).put("name", "手册.md")
                .put("revision", "7").putObject("chunk").put("index", 3).put("page", 0)
                .put("startLine", 8).put("endLine", 12).put("heading", "保修").put("text", "保修期限为两年");
        return hits;
    }

    @Override
    public ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query, String prior) {
        previous.set(prior);
        return search(principal, pins, query);
    }

    @Test
    void keepsOnlyOriginalTextAndBoundImagePointersForTheAudience() throws Exception {
        var pins = JSON.createArrayNode();
        pins.addObject().put("id", base).put("revision", "1");
        var hits = search(owner, pins, "保修");
        var first = (ObjectNode) hits.at("/0/chunk");
        first.put("kind", "text").put("parentText", "产品说明\n保修期限为两年")
                .put("parentIndex", 2).put("summary", "不能引用的摘要");
        first.putArray("faq").addObject().put("question", "不能引用的问答");
        String path = "/api/knowledge-bases/" + base + "/documents/" + doc;
        first.putArray("imageUrls").add(path + "/images/2").add("https://other.invalid")
                .add(path + "/images/3?secret");
        first.putArray("imageCaptions").add("图片提示一").add("外部提示").add("跨域");
        var image = hits.get(0).deepCopy();
        ((ObjectNode) image).putObject("chunk").put("index", 4).put("kind", "image")
                .put("text", "无法证明的内容").put("caption", "图片提示二").put("imageUrl", "https://other.invalid");
        hits.add(image);
        var evidence = KnowledgeEvidence.collect(pins, hits);
        assertTrue(evidence.context().contains("产品说明"));
        assertTrue(evidence.context().contains("保修期限为两年"));
        assertTrue(evidence.context().contains("图片提示一"));
        assertTrue(evidence.context().contains("图片提示二"));
        assertFalse(evidence.context().contains("不能引用的"));
        assertFalse(evidence.context().contains("无法证明的内容"));
        assertFalse(evidence.context().contains("外部提示"));
        assertFalse(evidence.sources().toString().contains("图片提示"));
        assertFalse(evidence.sources().toString().contains("两年"));
        assertEquals(1, evidence.sources().at("/0/chunk/imageUrls").size());
        assertEquals(path + "/images/2", evidence.sources().at("/0/chunk/imageUrls/0").asText());
        assertEquals(2, evidence.sources().at("/0/chunk/parentIndex").asInt());
        assertEquals(path + "/original", evidence.sources().at("/1/chunk/imageUrl").asText());
    }

    @Test
    void sameTurnCanRetryOnlyAnOfferedMissAndHistoryRequiresLiveSessionEvidence() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection()) { ProjectionFixture.install(connection); }
        var db = new Jdbc(source);
        var turns = new KnowledgeTurns(db, new ConfigurationStore(source).knowledge(this));
        String session = UUID.randomUUID().toString();
        var link = JSON.createObjectNode().put("id", session);
        var saved = JSON.createObjectNode().put("id", UUID.randomUUID().toString())
                .put("revision", 1).put("contentSha256", "a".repeat(64));
        saved.putObject("definition").putArray("members").addObject().putArray("knowledgeBindings")
                .addObject().put("id", base).put("revision", "1");
        noMatchQuery = "请问 A-12 保修期限是什么？";
        assertEquals("A-12 保修期限", KnowledgeTurns.compact(noMatchQuery));
        assertEquals("", KnowledgeTurns.compact("A-12 退货政策？"));
        var metadata = JSON.createObjectNode();
        turns.prepare(owner, owner, link, "first", noMatchQuery, metadata, saved);
        var request = JSON.createObjectNode().put("turnId", metadata.path("knowledgeTurn").asText())
                .put("questionSha256", ConfigurationStore.hash(noMatchQuery));
        var model = JSON.createObjectNode().put("studioKnowledge", DefinitionCompiler.knowledgeScope(owner, saved));
        model.set("owner", JSON.valueToTree(owner));
        var receipt = JSON.createObjectNode().put("inputEventId", "event-1").put("runId", "run-a");
        receipt.set("studio", metadata);
        db.tx(c -> Jdbc.update(c, """
                INSERT INTO studio_agent_delivery_view
                    (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                VALUES (?,?,?,?,?,?,'acknowledged',?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session,
                "first", "a".repeat(64), Jdbc.document(c, receipt.toString())));
        var retry = request.deepCopy().put("retry", true);
        assertThrows(ConfigurationStore.Failure.class, () -> turns.resolve(model, retry));
        var miss = turns.resolveContext(model, request);
        assertTrue(miss.path("context").asText().contains("未找到依据"));
        assertTrue(miss.path("retrySuggested").asBoolean());
        var answer = turns.resolveContext(model, retry);
        assertFalse(answer.has("retrySuggested"));
        assertTrue(answer.path("context").asText().contains("两年"));
        assertEquals(answer, turns.resolveContext(model, retry));
        assertEquals(answer, turns.resolveContext(model, request));
        assertEquals(2, searches.get());
        var timeline = JSON.createArrayNode();
        event(timeline, "user.message").put("text", noMatchQuery);
        event(timeline, "session.status_running").put("status", "running");
        event(timeline, "session.run_started").put("run_id", "run-a");
        event(timeline, "agent.message").put("text", "不能被带入检索的答复 [1]");
        event(timeline, "session.status_idle").put("status", "idle");
        turns.prepare(owner, owner, link, "next", "那续保呢？", JSON.createObjectNode(), saved, () -> timeline);
        assertEquals(noMatchQuery, previous.get());
        turns.prepare(owner, owner, link, "new", "今天天气怎么样？", JSON.createObjectNode(), saved,
                () -> { throw new AssertionError("Unrelated prompts must not read history"); });
        assertEquals("", previous.get());
        var other = link.deepCopy().put("id", UUID.randomUUID().toString());
        turns.prepare(owner, owner, other, "other", "那续保呢？", JSON.createObjectNode(), saved, () -> timeline);
        assertEquals("", previous.get());
        visible = false;
        turns.prepare(owner, owner, link, "hidden", "那续保呢？", JSON.createObjectNode(), saved, () -> timeline);
        assertEquals("", previous.get());
    }

    @Test
    void previewResolvesAsMemberAgainstIsolatedConsumerReceipt() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection()) { ProjectionFixture.install(connection); }
        var db = new Jdbc(source);
        var turns = new KnowledgeTurns(db, new ConfigurationStore(source).knowledge(this));
        var consumer = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        String session = UUID.randomUUID().toString();
        var link = JSON.createObjectNode().put("id", session);
        var saved = JSON.createObjectNode().put("id", UUID.randomUUID().toString())
                .put("revision", 1).put("contentSha256", "a".repeat(64));
        saved.putObject("definition").putArray("members").addObject().putArray("knowledgeBindings")
                .addObject().put("id", base).put("revision", "1");
        var metadata = JSON.createObjectNode();
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class,
                () -> turns.prepare(null, consumer, link, "first", "保修", metadata, saved)).status);
        assertEquals(0, searches.get());
        turns.prepare(owner, consumer, link, "first", "保修", metadata, saved);
        var request = JSON.createObjectNode().put("turnId", metadata.path("knowledgeTurn").asText())
                .put("questionSha256", ConfigurationStore.hash("保修"));
        var model = JSON.createObjectNode().put("studioKnowledge", DefinitionCompiler.knowledgeScope(owner, saved));
        model.set("source", JSON.valueToTree(owner));
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class, () -> turns.resolve(model, request)).status);
        var receipt = JSON.createObjectNode();
        receipt.set("studio", metadata);
        db.tx(c -> Jdbc.update(c, """
                INSERT INTO studio_agent_delivery_view
                    (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                VALUES (?,?,?,?,?,?,'dispatching',?)
                """, consumer.tenantId(), consumer.workspaceId(), consumer.userId(), session,
                "first", "a".repeat(64), Jdbc.document(c, receipt.toString())));
        assertTrue(turns.resolve(model, request).contains("保修期限为两年"));
        var stored = db.tx(c -> KnowledgeTurns.delivery(c, consumer, session, "first", request.path("turnId").asText()));
        assertEquals(doc, stored.at("/studio/knowledgeSources/0/documentId").asText());
        assertFalse(stored.toString().contains("保修期限"));
        visible = false;
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class, () -> turns.resolve(model, request)).status);
    }

    @Test
    void onlyAcknowledgedScopedTurnsResolveAndCiteWithRevocation() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection()) { ProjectionFixture.install(connection); }
        var db = new Jdbc(source);
        var resources = new Resources(db, new byte[32], Set.of());
        var store = new ConfigurationStore(source).knowledge(this);
        var catalog = JSON.createObjectNode();
        catalog.putArray("vaultIds");
        catalog.putArray("models").addObject().put("tenantId", owner.tenantId())
                .put("workspaceId", owner.workspaceId()).put("userId", owner.userId())
                .put("id", "demo").put("revision", "1").putObject("configuration")
                .put("modelName", "initial").put("credentialRef", "MODEL_KEY")
                .put("baseUrl", "https://example.org/v1");
        var compiler = new DefinitionCompiler(catalog, resources).knowledge(this);
        var definition = JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.at("/members/0");
        member.put("systemPrompt", "Explain").putObject("model").put("id", "demo").put("revision", "1");
        member.putArray("knowledgeBindings").addObject().put("id", base).put("revision", "1");
        var saved = store.save(owner, null, null, "agent", definition);
        String model = compiler.compile(owner, saved).path("model").asText().substring(7);
        String session = UUID.randomUUID().toString();
        db.tx(c -> Jdbc.update(c, "INSERT INTO studio_agent_session_view"
                + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,"
                + "created_at,official_session_id,official_runtime_session_id,official_chat_id)"
                + " VALUES (?,?,?,?,?,1,'agentscope-service-java-2.0.5',?,?,?,?)",
                owner.tenantId(), owner.workspaceId(), owner.userId(), session, saved.path("id").asText(),
                "2026-11-02T00:00:00Z", "session", "runtime", "chat"));
        var scopes = JSON.readTree("""
                [{"tenantId":"tenant-a","workspaceId":"space-a","officialTenant":"default",
                  "officialNamespace":"studio-tenant-a-space-a"}]
                """);
        var service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var root = URI.create("http://127.0.0.1:" + service.getAddress().getPort());
        String token = "synthetic-knowledge-reader-service-token";
        var links = new ExecutionLinks(source, store, compiler,
                new OfficialServiceClient(root, "controlled-token", scopes).runtime(root, token));
        var message = new AtomicReference<String>();
        var events = JSON.createArrayNode();
        service.createContext("/api/", exchange -> {
            try (exchange) {
                boolean send = exchange.getRequestURI().getPath().endsWith("/turns");
                if (send) message.set(JSON.readTree(exchange.getRequestBody()).path("message").asText());
                byte[] bytes = JSON.writeValueAsBytes(send ? JSON.createObjectNode().put("status", "running") : events);
                exchange.sendResponseHeaders(send ? 202 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        service.createContext("/internal/agent-models/", new InternalModelAccess(resources, token).knowledge(links));
        service.start();
        try {
            String question = "保修多久？";
            var receipt = links.send(owner, session, "first", question);
            assertFalse(receipt.toString().contains("knowledge"));
            assertFalse(message.get().contains("两年"));
            assertTrue(message.get().endsWith("\n" + question));
            assertEquals(receipt, links.send(owner, session, "first", question));
            assertEquals(1, searches.get());
            assertThrows(ConfigurationStore.Failure.class,
                    () -> links.send(owner, session, "forged", message.get()));
            String turn = message.get().substring(KnowledgeTurns.PREFIX.length(), KnowledgeTurns.PREFIX.length() + 64);
            var body = JSON.createObjectNode().put("turnId", turn)
                    .put("questionSha256", ConfigurationStore.hash(question));
            var client = HttpClient.newHttpClient();
            var request = HttpRequest.newBuilder(root.resolve("/internal/agent-models/" + model + "/knowledge"))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            assertEquals(401, client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            event(events, "user.message").put("text", message.get());
            event(events, "session.status_running").put("status", "running");
            event(events, "session.run_started").put("run_id", "run-a");
            event(events, "agent.message").put("text", "两年 [1] [99] [1]");
            event(events, "session.status_idle").put("status", "idle");
            var link = links.session(owner, session);
            var unresolved = links.runtimeEvents(owner, session, "0");
            assertFalse(LegacyExecutionProjection.runs(link, saved, unresolved).get(0).has("citations"));
            var authenticated = request.header("Authorization", "Bearer " + token).build();
            var context = client.send(authenticated, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, context.statusCode(), context.body());
            assertTrue(JSON.readTree(context.body()).path("context").asText().contains("两年"));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> links.knowledge.resolve(JSON.createObjectNode().put("studioKnowledge", "b".repeat(64)), body));
            body.put("questionSha256", ConfigurationStore.hash("different"));
            assertEquals(403, client.send(request.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            var raw = links.runtimeEvents(owner, session, "0");
            assertFalse(raw.toString().contains(turn));
            assertFalse(raw.toString().contains("保修期限"));
            var run = LegacyExecutionProjection.runs(link, saved, raw).get(0);
            assertEquals(question, run.path("input").asText());
            assertEquals(1, run.path("citations").size(), run.toString());
            assertEquals(doc, run.at("/citations/0/documentId").asText());
            assertEquals(3, run.at("/citations/0/chunk/index").asInt());
            assertEquals("7", run.at("/citations/0/revision").asText());
            visible = false;
            assertEquals(403, client.send(authenticated, HttpResponse.BodyHandlers.ofString()).statusCode());
            raw = links.runtimeEvents(owner, session, "0");
            assertFalse(LegacyExecutionProjection.runs(link, saved, raw).get(0).has("citations"));
        } finally {
            service.stop(0);
        }
    }

    private static ObjectNode event(ArrayNode events, String type) {
        int seq = events.size() + 1;
        return events.addObject().put("id", "event-" + seq)
                .put("seq", seq).put("type", type).putObject("payload");
    }
}
