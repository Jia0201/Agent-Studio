package io.agentstudio.platform.channels;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.StringJoiner;

class ExperiencePreviewHistoryTest {
    private static final String SCHEMA = "experience-directory.v1.schema.json";
    private final ExperienceChannelApiTest app = new ExperienceChannelApiTest();
    private String route;

    @BeforeEach
    void start(@TempDir Path pins) throws Exception {
        app.pins = pins;
        app.setup();
        route = "/api/studio/experiences/" + app.experienceId + "/preview/sessions";
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    private JsonNode read(String suffix) throws Exception {
        return app.management("GET", route + suffix, null, null);
    }

    private JsonNode reject(String suffix) throws Exception {
        return app.expect(400, app.request(app.manager, "GET", route + suffix, null, null, null, null));
    }

    @Test
    void scopesBeforeCountingAndPagingAndPreservesUnpagedResponse() throws Exception {
        String preview = app.token(app.preview());
        String first = app.send(preview, "one", null, "one").path("sessionId").asText();
        app.send(app.token(app.guest()), "guest", null, "guest");
        String second = app.send(preview, "two", null, "two").path("sessionId").asText();
        var legacy = read("");
        assertFalse(legacy.has("total"));
        assertEquals(2, legacy.path("items").size());
        var page = new ContractValidator(SCHEMA, "previewPage");
        var a = read("?pageSize=1");
        var b = read("?page=2&pageSize=1");
        assertTrue(page.valid(a) && page.valid(b));
        assertEquals(2, a.path("total").asInt());
        assertEquals(1, a.path("page").asInt());
        assertEquals(1, b.path("pageSize").asInt());
        assertEquals(2, b.path("page").asInt());
        assertEquals(1, a.path("items").size());
        assertEquals(1, b.path("items").size());
        assertEquals(legacy.at("/items/0"), a.at("/items/0"));
        assertEquals(legacy.at("/items/1"), b.at("/items/0"));
        assertEquals(Set.of(first, second), Set.of(a.at("/items/0/sessionId").asText(),
                b.at("/items/0/sessionId").asText()));
        var overflow = read("?page=3&pageSize=1");
        assertTrue(overflow.path("items").isEmpty());
        assertEquals(2, overflow.path("total").asInt());
        app.expect(401, app.request(app.anonymous, "GET", route + "?page=1", null, preview, null, null));
        reject("/" + first + "?page=1");
        assertEquals(3, app.gateway.turns.get());
    }

    @Test
    void pagedQueryUsesSharedExamplesAndRejectsDuplicatedOrUnauthorizedKeys() throws Exception {
        var fixtures = ConfigurationStore.JSON.readTree(Files.readString(
                Path.of("../studio-contracts/fixtures/experience-directory-v1.json")));
        var query = fixtures.path("previewQuery");
        for (var sample : query.path("valid")) {
            var page = read(params(sample));
            assertEquals(sample.path("page").asInt(1), page.path("page").asInt());
            assertEquals(sample.path("pageSize").asInt(12), page.path("pageSize").asInt());
            assertEquals(0, page.path("total").asInt(-1));
        }
        for (var sample : query.path("invalid")) {
            String code = sample.has("page") || sample.has("pageSize")
                    ? "INVALID_EXPERIENCE_PAGE" : "INVALID_QUERY";
            assertEquals(code, reject(params(sample)).path("code").asText());
        }
        assertEquals("DUPLICATE_QUERY_PARAMETER", reject("?page=1&page=2").path("code").asText());
        assertEquals(0, app.gateway.chats.get());
        assertEquals(0, app.gateway.turns.get());
    }

    private static String params(JsonNode sample) {
        var query = new StringJoiner("&", "?", "");
        sample.properties().forEach(entry -> query.add(entry.getKey() + "="
                + URLEncoder.encode(entry.getValue().asText(), UTF_8)));
        return query.toString();
    }

    @Test
    void projectsObservationIdForEachRunOnlyInManagementDetail() throws Exception {
        String preview = app.token(app.preview());
        String id = app.send(preview, "one", null, "one").path("sessionId").asText();
        app.complete(preview, id, "done");
        app.send(preview, "two", id, "two");
        var runs = read("/" + id).path("runs");
        assertEquals(2, runs.size());
        var summary = new ContractValidator(SCHEMA, "previewRun");
        for (var run : runs) {
            String key = String.join("\n", "studio:observed:v1", app.owner.tenantId(),
                    app.owner.spaceId(), id, run.path("id").asText());
            assertEquals(ContentDigests.sha256(key.getBytes(UTF_8)).substring(0, 32),
                    run.path("traceId").textValue());
            assertTrue(summary.valid(run));
        }
        for (var run : app.get(preview, "/sessions/" + id).path("runs"))
            assertFalse(run.has("traceId"));
    }
}
