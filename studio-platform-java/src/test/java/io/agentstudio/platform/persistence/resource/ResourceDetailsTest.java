package io.agentstudio.platform.persistence.resource;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.ResourceDetails;
import io.agentstudio.platform.persistence.resource.ResourceRows.*;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ResourceDetailsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private Connection db;

    @BeforeEach
    void createSchema() throws Exception {
        db = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var in = getClass().getResourceAsStream("/db/platform/resource-details.sql");
                var ddl = db.createStatement()) {
            assertNotNull(in);
            String source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : source.split(";")) {
                if (statement.isBlank()) continue;
                ddl.execute(statement.substring(0, statement.indexOf(" ENGINE="))
                        .replace("CONSTRAINT pk_id PRIMARY KEY", "PRIMARY KEY")
                        .replaceAll("UNIQUE KEY \\w+ ", "UNIQUE ")
                        .replaceAll(",\\s+KEY \\w+ \\([^)]+\\)", ""));
            }
        }
        db.setAutoCommit(false);
    }

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    private List<Row> project(String id, String kind, JsonNode body) throws Exception {
        ResourceDetails.write(db, PlatformSchema.CURRENT, id, kind, body);
        ResourceDetails.verify(db, id, kind, body);
        var rows = ResourceDetails.read(db, id, kind);
        assertEquals(rows.size(), rows.stream().map(r -> r.id).distinct().count());
        return rows;
    }

    @Test
    void skillIndexIsOrderedVersionedAndRolledBackWithParent() throws Exception {
        var draft = JSON.createObjectNode().put("skillId", "s").put("name", "指南")
                .put("contentDigest", "after")
                .put("publishedRevision", 1).put("lastPublishedDigest", "before");
        var files = draft.putArray("files");
        for (int i = 0; i < 128; i++)
            files.addObject().put("path", "examples/" + i + ".md")
                    .put("sha256", "hash" + i).put("size", i).put("text", i != 0);
        var rows = project("draft1", "skill-workspace", draft);
        assertEquals(129, rows.size());
        assertEquals("modified", ((SkillDetail) rows.get(0)).publishState);
        assertEquals(0, ((SkillFile) rows.get(1)).fileSize);
        assertFalse(((SkillFile) rows.get(1)).isText);
        assertEquals("examples/127.md", ((SkillFile) rows.get(128)).filePath);
        var release = JSON.readTree("""
                {"type":"skill","name":"指南","manifest":{"executionMode":"instruction_only",
                 "workspaceContentDigest":"before","workspaceArchiveHash":"fixed"}}
                """);
        var old = (SkillDetail) project("p1", "agent-resource", release).get(0);
        assertEquals("published", old.publishState);
        assertEquals("before", old.contentDigest);
        assertNull(old.entrypoint);
        try (var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE studio_skill_file SET file_size=0 WHERE ordinal_no=127");
        }
        assertThrows(IllegalStateException.class,
                () -> ResourceDetails.verify(db, "draft1", "skill-workspace", draft));
        db.rollback();
        assertTrue(ResourceDetails.read(db, "draft1", "skill-workspace").isEmpty());
        assertTrue(ResourceDetails.read(db, "p1", "agent-resource").isEmpty());
    }

    @Test
    void oldSnapshotsAreProjectedWithoutRewritingTheirFields() throws Exception {
        for (String type : List.of("script", "instruction")) {
            var body = JSON.createObjectNode().put("skillId", "s").put("skillType", type)
                    .put("name", "旧草稿").put("contentDigest", "fixed");
            var original = body.toString();
            var detail = (SkillDetail) project(type, "skill-workspace", body).get(0);
            assertEquals(original, body.toString());
            assertEquals("fixed", detail.contentDigest);
            assertEquals("draft", detail.publishState);
        }
    }

    @Test
    void onlyTheRequiredLegacyColumnReceivesAStorageMarker() throws Exception {
        var body = JSON.readTree("""
                {"type":"skill","name":"示例","manifest":{"executionMode":"sandbox",
                 "entrypoint":"scripts/main.py","pythonTarget":"py312","policyVersionId":"policy",
                 "packageHash":"archive","workspaceContentDigest":"digest"}}
                """);
        try (var sql = db.createStatement()) {
            sql.execute("ALTER TABLE studio_skill_detail ADD COLUMN skill_type VARCHAR(24) NOT NULL");
            ResourceDetails.write(db, PlatformSchema.LEGACY_SKILL_COLUMN, "old", "agent-resource", body);
            ResourceDetails.verify(db, "old", "agent-resource", body);
            sql.execute("ALTER TABLE studio_skill_detail ALTER COLUMN skill_type DROP NOT NULL");
            var detail = (SkillDetail) project("expanded", "agent-resource", body).get(0);
            assertEquals("archive", detail.packageHash);
            assertEquals("scripts/main.py", detail.entrypoint);
            try (var rows = sql.executeQuery(
                    "SELECT skill_type FROM studio_skill_detail ORDER BY version_id")) {
                assertTrue(rows.next());
                assertNull(rows.getString(1));
                assertTrue(rows.next());
                assertEquals("skill", rows.getString(1));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void mcpKeepsRequestAndResponseMappingsAndSeparatesPreviousChecks() throws Exception {
        var workspace = JSON.readTree("""
                {"configurationDigest":"new","connection":{"configurationDigest":"prior",
                 "observedAt":"2026-01-01T00:00:00Z","status":"failed"},
                 "publication":{"version":"3","resourceId":"r","resourceRevision":"4",
                 "configurationDigest":"prev"},"configuration":{"sourceType":"http","name":"订单",
                 "authentication":{"type":"bearer","credentialRef":{"id":"ref","revision":"7"}},
                 "tools":[{"name":"z","enabled":false},{"name":"find","enabled":true,
                 "request":{"method":"POST","url":"https://example.org/find","timeoutMs":500},
                 "mappings":[{"from":"","in":"body","target":""}],"inputSchema":{"type":"object"},
                 "response":{"fields":[{"name":"cost","from":"/total"}]}}]}}
                """);
        var rows = project("w1", "mcp-workspace", workspace);
        var mcp = (McpDetail) rows.get(0);
        assertEquals("modified", mcp.publishState);
        assertEquals("prior", mcp.checkDigest);
        assertEquals("new", mcp.configDigest);
        assertEquals(1, mcp.enabledCount);
        assertEquals(7L, mcp.credentialRevision);
        assertFalse(((McpTool) rows.get(1)).isEnabled);
        assertEquals(500, ((McpTool) rows.get(2)).timeoutMs);
        assertEquals("", ((McpMapping) rows.get(3)).targetName);
        assertEquals("cost", ((McpMapping) rows.get(4)).targetName);
        var remote = JSON.readTree("""
                {"name":"remote","type":"mcp",
                 "manifest":{"url":"https://example.org/mcp","allowedTools":["lookup"]}}
                """);
        var old = project("old", "agent-resource", remote);
        assertEquals("remote_mcp", ((McpDetail) old.get(0)).sourceType);
        assertEquals("lookup", ((McpTool) old.get(1)).toolName);
        var snapshot = JSON.readTree("""
                {"workspaceId":"w","configuration":{"sourceType":"http","name":"订单","tools":[]},
                 "publication":{"version":"3","configurationDigest":"a"}}
                """);
        var published = (McpDetail) project("p3", "mcp-workspace-publication", snapshot).get(0);
        assertEquals("w", published.workspaceId);
        assertEquals(3L, published.publicationNo);
        assertEquals("published", published.publishState);
    }

    @Test
    void unknownOperationIsNeverInterpretedAsSuccessful() throws Exception {
        var operation = JSON.readTree("""
                {"operationId":"op","workspaceId":"w","tool":"lookup","configurationDigest":"a",
                 "state":"unknown","startedAt":"2026-01-01T00:00:00Z","arguments":{"x":1}}
                """);
        var record = (McpOperation) project("v1", "mcp-workspace-operation", operation).get(0);
        assertEquals("unknown", record.operationState);
        assertNull(record.completedMs);
        assertNull(record.isApplicable);
        assertFalse(JSON.valueToTree(record).has("arguments"));
        assertTrue(project("v2", "agent-resource", JSON.readTree("{\"type\":\"memory\"}")).isEmpty());
    }

    @Test
    void homeAndExperienceKeepIndependentDraftAndPublishedReferences() throws Exception {
        var home = JSON.readTree("""
                {"document":{"kind":"mobile_home","name":"主页","applicationId":null,
                 "style":"chatgpt","title":"","description":"","inputPlaceholder":"输入",
                 "showHistory":true,"showAttachments":false,"showVoice":false,"questions":["a","b"]}}
                """);
        var rows = project("h1", "mobile-home", home);
        assertNull(((MobileHome) rows.get(0)).applicationId);
        assertTrue(((MobileHome) rows.get(0)).isAttachmentVisible);
        ((ObjectNode) home.path("document")).put("inputsVersion", 1);
        var edited = project("h2", "mobile-home", home);
        assertFalse(((MobileHome) edited.get(0)).isAttachmentVisible);
        assertEquals("b", ((HomeQuestion) rows.get(2)).questionText);
        var pointer = JSON.readTree("""
                {"homeId":"h","versionIdPinned":"h1","revisionPinned":2}
                """);
        assertEquals("h1", ((HomePublication) project("ref", "mobile-publication", pointer)
                .get(0)).pinnedVersionId);
        var app = JSON.readTree("""
                {"draft":{"name":"测试","applicationId":"next","homeId":"new"},"enabled":false,
                 "publication":{"version":"2","applicationId":"old","homeId":"h","homeVersionId":"h1",
                 "publishedAt":"2026-01-01T00:00:00Z","embedOrigins":["https://example.org"]}}
                """);
        var details = project("v2", "experience", app);
        var released = (ExperienceApp) details.get(0);
        assertFalse(released.isEnabled);
        assertEquals("next", released.applicationId);
        assertEquals("old", released.publishedApplicationId);
        assertEquals("https://example.org", ((ExperienceOrigin) details.get(1)).originValue);
        var card = JSON.readTree("""
                {"document":{"kind":"result_card","name":"卡片","type":"summary","tone":"light"},
                 "publishedVersionId":"first"}
                """);
        assertEquals("first", ((DesignDocument) project("c1", "result-card", card).get(0)).publishedVersionId);
    }

    @Test
    void rejectedPayloadsDoNotAutocommitPartialParent() throws Exception {
        db.setAutoCommit(true);
        var pointer = JSON.readTree("""
                {"homeId":"h","versionIdPinned":"h1","revisionPinned":2}
                """);
        assertThrows(IllegalStateException.class,
                () -> ResourceDetails.write(db, PlatformSchema.CURRENT, "new", "mobile-publication", pointer));
        db.setAutoCommit(false);
        assertTrue(ResourceDetails.read(db, "new", "mobile-publication").isEmpty());
    }
}
