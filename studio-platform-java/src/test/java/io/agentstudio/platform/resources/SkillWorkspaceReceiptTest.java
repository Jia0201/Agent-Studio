package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Poll lost acknowledgments through the real authenticated workbench without repeating a write. */
class SkillWorkspaceReceiptTest {
    private static final String BASE = WorkspaceHttpApiTest.SKILLS;
    private final WorkspaceHttpApiTest http = new WorkspaceHttpApiTest();

    @BeforeEach
    void start() throws Exception {
        http.setup();
    }

    @AfterEach
    void stop() {
        http.stop();
    }

    private JsonNode get(int status, String path) throws Exception {
        return http.body(status, http.send("GET", BASE + path, null, null, null));
    }

    @Test
    void readsOnlyTheAuthenticatedOperationAndKeepsPublishedVersionsUnchanged() throws Exception {
        var doc = (ObjectNode) JSON.readTree(Files.readString(
                Path.of("../studio-contracts/fixtures/skill-workspace-document.json")));
        String key = id(), path = "/requests/" + key + "?action=";
        var created = http.body(201, http.send("POST", BASE, doc, key, null));
        String skill = created.path("id").asText();
        String filter = "&id=" + skill;
        doc.put("expectedRevision", "1").put("description", "Second draft");
        var saved = http.body(200, http.send("PUT", BASE + "/" + skill, doc, key, null));
        var published = http.body(200, http.send("POST", BASE + "/" + skill + "/publish",
                Map.of("expectedRevision", "2", "contentDigest", saved.path("contentDigest")), key, null));
        assertEquals(created, get(200, path + "create"));
        assertEquals(saved, get(200, path + "save" + filter));
        assertEquals(published, get(200, path + "publish" + filter));
        assertEquals(1, get(200, "/" + skill + "/versions").path("items").size());
        assertEquals("SKILL_RECEIPT_MISSING", get(404, path + "save&id=" + id()).path("error").asText());
        get(400, path + "save");
        get(400, path + "create" + filter);
        get(400, path + "publish" + filter + "&userId=" + id());
        http.body(401, http.request(http.anonymous, "GET", BASE + path + "create", null, null, null, null));
        assertFalse(get(200, "/" + skill).at("/capabilities/scriptExecution").asBoolean(true));
        var unavailable = http.body(503, http.send("POST", BASE + "/" + skill + "/sandbox-run",
                Map.of(), id(), null));
        assertEquals("SANDBOX_RUNTIME_NOT_AVAILABLE", unavailable.path("error").asText());
    }
}
