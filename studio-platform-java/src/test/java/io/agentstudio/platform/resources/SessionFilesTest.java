package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import javax.imageio.ImageIO;

/** H2 and private in-memory blobs. No real user, external storage or model is needed. */
class SessionFilesTest {
    private final SkillPackagesApiTest fixture = new SkillPackagesApiTest();
    private final String session = id(), runtime = "exec_" + id().replace("-", ""), run = id();
    private SessionFiles files;
    private WorkspacePrincipal owner;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        owner = fixture.actor.principal();
        files = new SessionFiles(fixture.resources, fixture.api.blobs, true);
        link(owner, session, runtime);
    }

    private void link(WorkspacePrincipal principal, String sessionId, String runtimeId) throws Exception {
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                    (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                     agent_id,configuration_revision,engine,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, principal.tenantId(), principal.workspaceId(), principal.userId(), sessionId,
                runtimeId, runtimeId, id(), 1L, "pi-agent-java-0.1.0", Instant.now().toString()));
    }

    @AfterEach
    void close() throws Exception {
        fixture.db.read(c -> {
            c.createStatement().execute("SHUTDOWN");
            return null;
        });
    }

    private static ObjectNode upload(String name, byte[] bytes) {
        return JSON.createObjectNode().put("name", name)
                .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
    }

    private static ArrayNode textFile(String name, String text) {
        return SessionFiles.validate(JSON.createArrayNode().add(upload(name, text.getBytes(StandardCharsets.UTF_8))));
    }

    private ObjectNode request(String action) {
        return JSON.createObjectNode().put("tenantId", owner.tenantId())
                .put("workspaceId", owner.workspaceId()).put("userId", owner.userId())
                .put("officialRuntimeSessionId", runtime).put("runId", run)
                .put("operationId", id()).put("action", action);
    }

    @Test
    void validatesNamesAndCanonicalBytesBeforeAnyWrite() {
        for (var invalid : List.of("../x.txt", "/x.txt", "\\x.txt", "x.txt ", " x.csv", ".hidden.txt", "a:b.txt",
                "x.py", "a\u202e.txt", "x\u0001.csv", "e\u0301.log", "图".repeat(81) + ".md", "a".repeat(125) + ".jpg"))
            assertThrows(Failure.class, () -> textFile(invalid, "test"));
        for (var bad : List.of(
                upload("a.txt", new byte[] {(byte) 255}),
                upload("a.txt", new byte[0]).put("contentBase64", "YQ"),
                upload("a.txt", new byte[0]).put("id", id()),
                upload("a.bin", new byte[1048577])))
            assertThrows(Failure.class, () -> SessionFiles.validate(JSON.createArrayNode().add(bad)));
        var batch = JSON.createArrayNode().add(upload("A.txt", new byte[0])).add(upload("a.TXT", new byte[0]));
        assertThrows(Failure.class, () -> SessionFiles.validate(batch));
        var max = JSON.createArrayNode().add(upload("a.bin", new byte[1048576])).add(upload("b.bin", new byte[1048576]));
        assertEquals(2, SessionFiles.validate(max).size());
        assertThrows(Failure.class, () -> SessionFiles.validate(max.add(upload("c.bin", new byte[1]))));
        var many = JSON.createArrayNode();
        for (int i = 0; i < 9; i++) many.add(upload(i + ".md", new byte[0]));
        assertThrows(Failure.class, () -> SessionFiles.validate(many));
        assertEquals(0, fixture.writes.get());
    }

    @Test
    void encryptedReceiptsAreScopedToTheOwnerSessionAndTurn() throws Exception {
        String marker = id();
        byte[] bytes = marker.getBytes(StandardCharsets.UTF_8);
        var normalized = SessionFiles.validate(JSON.createArrayNode()
                .add(upload("笔记.md", bytes)).add(upload("empty.txt", new byte[0])));
        var metadata = files.begin(owner, runtime, run, normalized);
        assertEquals(4, metadata.get(0).size());
        assertEquals("笔记.md", metadata.get(0).path("name").asText());
        assertFalse(metadata.toString().contains("contentBase64"));
        var restarted = new SessionFiles(fixture.resources, fixture.api.blobs, false);
        assertEquals(metadata, restarted.begin(owner, runtime, run, normalized));
        assertEquals(2, fixture.writes.get());
        assertThrows(Failure.class, () -> files.begin(owner, runtime, run, textFile("other.txt", marker)));
        var inputs = restarted.inputs(owner, runtime, run);
        assertEquals(5, inputs.get(0).size());
        assertEquals(inputs.get(0).path("contentBase64"), normalized.get(0).path("contentBase64"));
        String file = metadata.get(0).path("id").asText();
        assertEquals(metadata.get(0), files.metadata(owner, session, run, file));
        assertArrayEquals(bytes, files.download(owner, session, run, file));
        assertEquals(0, files.download(owner, session, run, metadata.get(1).path("id").asText()).length);
        for (var other : List.of(new WorkspacePrincipal(id(), owner.workspaceId(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), id(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id()))) {
            assertThrows(Failure.class, () -> files.download(other, session, run, file));
            assertThrows(Failure.class, () -> files.inputs(other, runtime, run));
        }
        String otherSession = id();
        link(owner, otherSession, "exec_" + id().replace("-", ""));
        assertThrows(Failure.class, () -> files.download(owner, otherSession, run, file));
        assertThrows(Failure.class, () -> files.download(owner, session, id(), file));
        assertThrows(Failure.class, () -> files.inputs(owner, runtime, id()));
        for (var blob : fixture.objects.entrySet()) {
            assertFalse(blob.getKey().contains(owner.userId()));
            assertFalse(blob.getKey().contains("笔记"));
            assertFalse(new String(blob.getValue(), StandardCharsets.US_ASCII)
                    .contains(normalized.get(0).path("contentBase64").textValue()));
            blob.getValue()[0] ^= 1;
        }
        assertThrows(Failure.class, () -> files.download(owner, session, run, file));
    }

    @Test
    void eachModeOnlyAcceptsItsOwnStoredSessions() throws Exception {
        var strict = new SessionFiles(fixture.resources, fixture.api.blobs, true,
                io.agentstudio.platform.config.SessionMode.REQUIRED);
        String strictRuntime = "sbx_" + id().replace("-", "");
        String strictSession = id();
        link(owner, strictSession, strictRuntime);
        var input = textFile("test.txt", "ok");
        assertThrows(Failure.class, () -> strict.begin(owner, runtime, run, input));
        assertThrows(Failure.class, () -> files.begin(owner, strictRuntime, run, input));
        assertEquals(0, fixture.writes.get());
        var file = strict.begin(owner, strictRuntime, run, input).at("/0/id").asText();
        assertThrows(Failure.class, () -> files.download(owner, strictSession, run, file));
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), strict.download(owner, strictSession, run, file));
    }

    @Test
    void rejectsInconsistentOfficialSessionBindingsAndDisabledConfiguration() throws Exception {
        assertFalse(JSON.valueToTree(SessionFiles.capabilities(null).body()).path("enabled").booleanValue());
        assertTrue(JSON.valueToTree(SessionFiles.capabilities(files).body()).path("scriptFiles").booleanValue());
        fixture.db.tx(c -> update(c, "UPDATE studio_agent_session_view SET official_session_id=? WHERE session_id=?",
                "exec_" + id().replace("-", ""), session));
        assertThrows(Failure.class, () -> files.begin(owner, runtime, run, textFile("test.txt", "ok")));
        assertEquals(0, fixture.writes.get());
    }

    @Test
    void virtualChannelOwnerCanOnlyWriteAfterBeginningAndCannotResubmitAnUnknownWrite() throws Exception {
        var guest = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), "virtual_" + id());
        String conversation = id(), official = "exec_" + id().replace("-", ""), operation = id();
        link(guest, conversation, official);
        var output = textFile("generated.txt", "ok");
        assertThrows(Failure.class, () -> files.save(guest, official, run, operation, output));
        assertTrue(files.begin(guest, official, run, JSON.createArrayNode()).isEmpty());
        var invalid = output.deepCopy();
        ((ObjectNode) invalid.get(0)).put("size", 0);
        assertThrows(Failure.class, () -> files.save(guest, official, run, operation, invalid));
        var saved = files.save(guest, official, run, operation, output);
        assertEquals(saved, files.save(guest, official, run, operation, output));
        assertTrue(files.inputs(guest, official, run).isEmpty());
        String file = saved.get(0).path("id").asText();
        assertArrayEquals(new byte[] {'o', 'k'}, files.download(guest, conversation, run, file));
        assertThrows(Failure.class, () -> files.download(owner, conversation, run, file));
        String uncertain = id();
        var next = textFile("another.txt", "pending");
        fixture.failStore = true;
        assertThrows(Failure.class, () -> files.save(guest, official, run, uncertain, next));
        fixture.failStore = false;
        assertEquals("SESSION_FILE_WRITE_UNKNOWN", assertThrows(Failure.class,
                () -> files.save(guest, official, run, uncertain, next)).getMessage());
        assertThrows(Failure.class, () -> files.save(guest, official, run, id(), next));
        assertEquals(2, fixture.writes.get());
    }

    @Test
    void builderFilesRequireTheCorrectLeaseAndStayDownloadableAfterSuccess() throws Exception {
        String builder = id(), official = "exec_" + id().replace("-", "");
        var inputs = textFile("note.md", "draft");
        var store = new BuilderStore(fixture.db);
        assertThrows(Failure.class, () -> files.beginBuilder(owner, official, builder, run, inputs));
        var lease = store.begin(owner, builder, 0, id(), "a".repeat(64), "start");
        assertThrows(Failure.class, () -> files.beginBuilder(owner, official, builder, run, textFile("data.docx", "x")));
        var metadata = files.beginBuilder(owner, official, builder, run, inputs);
        assertEquals(metadata, files.beginBuilder(owner, official, builder, run, inputs));
        assertEquals(1, files.inputs(owner, official, run).size());
        String file = metadata.at("/0/id").asText();
        assertThrows(Failure.class, () -> files.download(owner, session, run, file));
        var complete = JSON.createObjectNode().put("id", builder).put("revision", 1).put("mode", "smart");
        complete.putObject("draft").put("name", "test");
        store.complete(owner, lease, complete, false);
        assertThrows(Failure.class, () -> files.inputs(owner, official, run));
        assertEquals(metadata.get(0), files.metadata(owner, builder, run, file));
    }

    @Test
    void scriptsAreRequiredForOfficeAndOtherOpaqueInputs() throws Exception {
        var plain = new SessionFiles(fixture.resources, fixture.api.blobs, false);
        for (String type : List.of("zip", "bin", "xlsx", "pptx", "docx"))
            assertThrows(Failure.class, () -> plain.begin(owner, runtime, run, textFile("data." + type, "")));
        assertEquals(0, fixture.writes.get());
        assertEquals(1, plain.begin(owner, runtime, run, textFile("note.md", "ok")).size());
        assertEquals(1, files.begin(owner, runtime, id(), textFile("data.bin", "")).size());
    }

    @Test
    void outputBudgetAggregatesDistinctOperationsWithoutChargingReplays() throws Exception {
        files.begin(owner, runtime, run, JSON.createArrayNode());
        String operation = id();
        var one = textFile("a.txt", "x");
        var metadata = files.save(owner, runtime, run, operation, one);
        assertThrows(Failure.class, () -> files.save(owner, runtime, run, id(), textFile("A.TXT", "other")));
        for (int i = 1; i < 8; i++) files.save(owner, runtime, run, id(), textFile(i + ".txt", ""));
        assertEquals(metadata, files.save(owner, runtime, run, operation, one));
        assertEquals(413, assertThrows(Failure.class,
                () -> files.save(owner, runtime, run, id(), textFile("nine.txt", ""))).status);
        String next = id();
        files.begin(owner, runtime, next, JSON.createArrayNode());
        var full = SessionFiles.validate(JSON.createArrayNode().add(upload("1.bin", new byte[1048576]))
                .add(upload("2.bin", new byte[1048576])));
        files.save(owner, runtime, next, id(), full);
        assertEquals(413, assertThrows(Failure.class, () -> files.save(owner, runtime, next, id(), one)).status);
        assertEquals(10, fixture.writes.get());
    }

    @Test
    void textToolsAreLimitedToApprovedFieldsAndCurrentInputIds() throws Exception {
        var batch = textFile("note.txt", "📎" + "中".repeat(16385));
        String file = files.begin(owner, runtime, run, batch).at("/0/id").asText();
        var read = request("read").put("id", file).put("offset", 1);
        var page = SessionFileAccess.execute(files, read);
        assertEquals("中".repeat(16384), page.path("output").asText());
        assertEquals(16385, page.path("nextOffset").intValue());
        var last = SessionFileAccess.execute(files, read.deepCopy().put("offset", 16385));
        assertEquals("中", last.path("output").asText());
        assertFalse(last.has("nextOffset"));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, read.deepCopy().put("offset", -1)));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, read.deepCopy().put("path", "/other")));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, read.deepCopy().put("id", id())));
        var write = request("write").put("name", "report.md").put("text", "ok");
        var written = SessionFileAccess.execute(files, write);
        assertEquals(written, SessionFileAccess.execute(files, write));
        String generated = written.at("/artifacts/0/id").asText();
        assertTrue(files.metadata(owner, session, run, generated).has("sha256"));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, read.deepCopy().put("id", generated)));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, write.deepCopy().put("name", "test.jpg")));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, write.deepCopy().put("text", "文".repeat(22000))));
    }

    @Test
    void mediaChecksBothTheFormatAndTheExtension() throws Exception {
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes));
        var uploads = JSON.createArrayNode().add(upload("view.PNG", bytes.toByteArray()))
                .add(upload("ignored.bin", bytes.toByteArray()));
        try (var pdf = new PDDocument()) {
            pdf.addPage(new PDPage());
            bytes.reset();
            pdf.save(bytes);
            uploads.add(upload("sample.pdf", bytes.toByteArray()));
        }
        files.begin(owner, runtime, run, SessionFiles.validate(uploads));
        var media = SessionFileAccess.execute(files, request("media")).path("media");
        assertEquals(2, media.size());
        assertEquals("image/png", media.get(0).path("mimeType").asText());
        assertEquals("application/pdf", media.get(1).path("mimeType").asText());
        String other = id();
        files.begin(owner, runtime, other, SessionFiles.validate(
                JSON.createArrayNode().add(upload("fake.jpg", bytes.toByteArray()))));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, request("media").put("runId", other)));
    }

    @Test
    void workbenchDownloadRequiresALoginAndReturnsOnlyPrivateBytes() throws Exception {
        String token = Passwords.token();
        long now = System.currentTimeMillis();
        fixture.db.tx(c -> update(c, "INSERT INTO studio_auth_session_view"
                + " (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                Passwords.digest(token), owner.userId(), owner.workspaceId(), now + 3600000, now));
        var base = new WorkbenchFixture(new Accounts(fixture.db, true), fixture.resources, Set.of(), false).build();
        var api = new WorkbenchApi(base.identity(), base.directories(), base.resources(), base.consumers(),
                List.of((exchange, actor) -> SessionFiles.handle(exchange, actor, files)), null, null);
        String file = files.begin(owner, runtime, run, textFile("私人笔记.txt", "private text")).at("/0/id").asText();
        try (var server = new PlatformServer(0, new ConfigurationStore(fixture.db.source), Map.of(), null, api)) {
            server.start();
            var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
            String prefix = "http://127.0.0.1:" + server.port() + "/api/agent-session-files";
            var get = HttpRequest.newBuilder(URI.create(prefix));
            var body = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(get.build(), body).statusCode());
            get.header("Cookie", "studio_session=" + token);
            var flags = client.send(get.build(), body);
            assertEquals(200, flags.statusCode());
            assertTrue(JSON.readTree(flags.body()).path("enabled").asBoolean());
            String download = prefix + "/" + session + "/" + run + "/" + file;
            var result = client.send(get.uri(URI.create(download)).build(), body);
            assertEquals(200, result.statusCode());
            assertEquals("private text", result.body());
            assertTrue(result.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"));
            assertTrue(result.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            assertEquals("nosniff", result.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals(404, client.send(get.uri(URI.create(download.replace(run, id()))).build(), body).statusCode());
        }
    }

    @Test
    void internalRouteRequiresExistingServiceAuthentication() throws Exception {
        String token = id();
        files.begin(owner, runtime, run, JSON.createArrayNode());
        try (var server = new PlatformServer(0, new ConfigurationStore(fixture.db.source), Map.of())) {
            server.modelCredentials(new InternalModelAccess(fixture.resources, token).sessionFiles(files));
            server.start();
            var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
            var endpoint = URI.create("http://127.0.0.1:" + server.port() + SessionFileAccess.PATH);
            var post = HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json(request("write")
                            .put("name", "note.md").put("text", "ok"))));
            var body = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(post.build(), body).statusCode());
            assertEquals(0, fixture.writes.get());
            var result = client.send(post.header("Authorization", "Bearer " + token).build(), body);
            assertEquals(200, result.statusCode());
            assertEquals("note.md", JSON.readTree(result.body()).at("/artifacts/0/name").asText());
            assertFalse(result.body().contains("contentBase64"));
        }
    }
}
