package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

/** Real authenticated management routes with the same relational tables as other private resources. */
class ToolWorkspaceHttpTest extends AccountHttpFixture {
    private static final String ROOT = "/studio/tools";

    private ObjectNode config(String fn) {
        var cfg = ConfigurationStore.JSON.createObjectNode()
                .put("kind", "python").put("functionName", fn)
                .put("source", "def main(input):\n    return {'answer': input['amount'] * 2}\n")
                .put("name", "积分查询").put("description", "Return twice the amount");
        var schema = cfg.putObject("inputSchema").put("type", "object").put("additionalProperties", false);
        schema.putObject("properties").putObject("amount").put("type", "integer").put("minimum", 1);
        schema.putArray("required").add("amount");
        return cfg;
    }

    private HttpResponse<String> patch(String path, String revision, ObjectNode cfg) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api" + path))
                .header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1")
                .header("Content-Type", "application/json").header("If-Match", revision)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method("PATCH", HttpRequest.BodyPublishers.ofString(Jdbc.json(cfg))).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode create(String fn) throws Exception {
        return ok(call("POST", ROOT, config(fn), true, "create-" + fn));
    }

    private HttpResponse<String> delete(String path, String revision, String key) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api" + path))
                .header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1")
                .header("If-Match", revision).header("Idempotency-Key", key).DELETE().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test void deleteIsScopedVersionedAndRetiresBothTheDraftAndPublication() throws Exception {
        var path = ROOT + "/" + create("retire").get("id").asText();
        assertEquals(403, call("DELETE", path, null, false, "deny").statusCode());
        assertEquals(428, call("DELETE", path, null, true, "missing").statusCode());
        var release = publish(path, "1");
        var version = path + "/versions/" + release.get("publishedVersionId").asText();
        assertEquals(409, delete(path, "1", "stale").statusCode());
        assertEquals(release, ok(call("GET", version, null)));
        ok(patch(path, "2", config("modified")));
        var receipt = ok(delete(path, "\"3\"", "retire"));
        assertTrue(receipt.path("ok").asBoolean());
        assertEquals(receipt, ok(delete(path, "3", "retire")));
        assertEquals(409, delete(path, "4", "retire").statusCode());
        assertEquals(404, call("GET", path, null).statusCode());
        assertEquals(404, call("GET", version, null).statusCode());
        assertTrue(ok(call("GET", "/agent-resources", null)).path("items").isEmpty());
        var draft = ROOT + "/" + create("unpublished").get("id").asText();
        assertTrue(ok(delete(draft, "1", "draft")).path("ok").asBoolean());
        assertEquals(0, ok(call("GET", ROOT, null)).path("total").intValue());
    }

    private JsonNode publish(String path, String revision) throws Exception {
        return ok(call("POST", path + "/publish", Map.of("expectedRevision", revision), true, "publish-" + revision));
    }

    @Test void httpEncodingsArePinnedAndTestFilesNeverEnterDrafts() throws Exception {
        var cfg = config("receipt").put("kind", "http").put("method", "POST")
                .put("url", "http://127.0.0.1:1/upload").put("contentType", "multipart/form-data");
        cfg.remove("source");
        assertEquals(400, call("POST", ROOT, cfg.put("fileField","amount"), true, "duplicate-field").statusCode());
        cfg.put("fileField", "file");
        var draft = ok(call("POST", ROOT, cfg, true, "create-upload"));
        var path = ROOT + "/" + draft.path("id").asText();
        var test = ConfigurationStore.JSON.createObjectNode().put("expectedRevision", "1");
        test.putObject("arguments").put("amount", 3);
        assertEquals(400, call("POST", path + "/test", test, true, "no-file").statusCode());
        var files = test.putArray("files");
        var part = files.addObject().put("name", "../file.bin").put("contentBase64", "AA==");
        assertEquals(400, call("POST", path + "/test", test, true, "path").statusCode());
        part.put("name", "file.bin");
        files.add(part.deepCopy().put("name", "FILE.bin"));
        assertEquals(400, call("POST", path + "/test", test, true, "case-clash").statusCode());
        files.remove(1);
        part.put("contentBase64", java.util.Base64.getEncoder().encodeToString(new byte[1_048_577]));
        assertEquals(413, call("POST", path + "/test", test, true, "too-large").statusCode());
        part.put("contentBase64", java.util.Base64.getEncoder().encodeToString(new byte[65536]));
        // This address has no connection grant. A valid large payload reaches the policy check only.
        assertEquals(403, call("POST", path + "/test", test, true, "denied").statusCode());
        assertEquals(draft, ok(call("GET", path, null)));
        var release = publish(path,"1");
        var update = cfg.deepCopy();
        update.remove("fileField");
        update.put("contentType", "application/x-www-form-urlencoded");
        assertEquals(update, ok(patch(path, "2", update)).get("configuration"));
        assertEquals(cfg, ok(call("GET", path + "/versions/" + release.path("publishedVersionId").asText(), null))
                .get("configuration"));
        assertEquals(400, patch(path, "3", update.put("method", "DELETE")).statusCode());
        update.remove("contentType");
        assertEquals(update, ok(patch(path, "3", update)).get("configuration"));
        assertEquals(update, publish(path, "4").get("configuration"));
        update.put("method", "PUT");
        assertEquals(update, ok(patch(path, "5", update)).get("configuration"));
        assertEquals(update, publish(path, "6").get("configuration"));
    }

    @Test void draftsReleasePinnedFunctionsAndNeverReturnSourceInBindingLists() throws Exception {
        var source = config("points");
        var created = create("points");
        String createdAt = created.path("createdAt").asText();
        assertEquals(createdAt, java.time.Instant.parse(createdAt).toString());
        assertEquals(created, create("points"));
        assertEquals(409, call("POST", ROOT, config("other"), true, "create-points").statusCode());
        var path = ROOT + "/" + created.path("id").asText();
        assertEquals("draft", created.path("status").asText());
        assertEquals(source, created.path("configuration"));
        assertEquals(created, ok(call("GET", path, null)));
        assertTrue(ok(call("GET", "/agent-resources", null)).path("items").isEmpty());
        var published = publish(path, "1");
        assertEquals("published", published.path("status").asText());
        assertEquals(published, publish(path, "1"));
        String version = published.path("publishedVersionId").asText();
        var binding = ok(call("GET", "/agent-resources", null)).at("/items/0");
        assertEquals("tool", binding.path("type").asText());
        assertEquals(version, binding.path("versionId").asText());
        assertEquals("points", binding.at("/manifest/functionName").asText());
        assertFalse(binding.toString().contains("def main"));
        var changed = config("points_v2").put("source", "def main(input):\n    return {'answer': 0}\n");
        assertEquals(409, patch(path, "1", changed).statusCode());
        var draft = ok(patch(path, published.get("revision").asText(), changed));
        assertEquals("modified", draft.get("status").asText());
        var listed = ok(call("GET", ROOT, null)).at("/items/0");
        assertEquals(createdAt, listed.path("createdAt").asText());
        assertEquals(createdAt, draft.path("createdAt").asText());
        assertEquals(draft.get("updatedAt"), listed.get("updatedAt"));
        assertEquals(version, draft.get("publishedVersionId").asText());
        var release = publish(path, draft.get("revision").asText());
        assertNotEquals(version, release.get("publishedVersionId").asText());
        var pinned = ok(call("GET", path + "/versions/" + version, null));
        assertEquals(source, pinned.get("configuration"));
        assertEquals(version, pinned.get("publishedVersionId").asText());
        var other = ROOT + "/" + create("other").get("id").asText();
        assertEquals(404, call("GET", other + "/versions/" + version, null).statusCode());
        resetClient();
        assertEquals(401, call("GET", path, null).statusCode());
    }

    @Test void validatesBeforeDispatchAndUsesAuthenticatedOwnerForSearchAndVersionReadback() throws Exception {
        var first = create("function_alpha");
        var path = ROOT + "/" + first.get("id").asText();
        create("function_beta");
        var result = ok(call("GET", ROOT + "?search=FUNCTION_&kind=python&status=draft&page=2&pageSize=1", null));
        assertEquals(2, result.path("total").asInt());
        assertEquals(1, result.path("items").size());
        assertFalse(result.toString().contains("def main"));
        assertEquals(0, ok(call("GET", ROOT + "?kind=java", null)).get("total").asInt());
        assertEquals(0, ok(call("GET", ROOT + "?search=%25", null)).get("total").asInt());
        assertEquals(400, call("POST", ROOT, config("studio_bad"), true, "illegal").statusCode());
        var bad = config("reserved");
        bad.withObject("/inputSchema").put("$ref", "#");
        assertEquals(400, call("POST", ROOT, bad, true, "bad-schema").statusCode());
        assertEquals(403, call("POST", ROOT, config("no_csrf"), false, "csrf").statusCode());
        var args = Map.of("arguments", Map.of("amount", 0), "expectedRevision", "1");
        assertEquals(400, call("POST", path + "/test", args, true, "invalid").statusCode());
        var valid = Map.of("arguments", Map.of("amount", 3), "expectedRevision", "1");
        assertEquals(503, call("POST", path + "/test", valid, true, "no-sandbox").statusCode());
        assertEquals(503, call("POST", path + "/test", valid, true, "no-sandbox").statusCode());
        assertEquals(409, call("POST", path + "/test", args, true, "no-sandbox").statusCode());
        String password = UUID.randomUUID() + "Xy1!";
        accounts.bootstrap("19900000002", password, "工具测试成员");
        resetClient();
        login("19900000002", password);
        assertEquals(404, call("GET", path, null).statusCode());
        assertEquals(0, ok(call("GET", ROOT, null)).get("total").asInt());
        assertEquals(404, call("POST", path + "/test", valid, true, "foreign").statusCode());
        assertEquals(404, delete(path, "1", "foreign-delete").statusCode());
    }

    @Test void onlySupportedImplementationsCanBePublishedWithDistinctFunctionNames() throws Exception {
        var http = config("fetch_price").put("kind", "http").put("method", "GET")
                .put("url", "https://example.org/prices");
        http.remove("source");
        var java = config("java_price").put("kind", "java").put("source",
                "public class Main { public static Object main(com.fasterxml.jackson.databind.JsonNode input)"
                        + " { return input; } }");
        var node = config("node_price").put("kind", "node")
                .put("source", "function main(input) { return input; }");
        for (var item : new ObjectNode[] {http, java, node, config("python_price")}) {
            var saved = ok(call("POST", ROOT, item, true, item.path("kind").asText()));
            var released = publish(ROOT + "/" + saved.path("id").asText(), "1");
            assertEquals(item, released.get("configuration"));
        }
        assertEquals(4, ok(call("GET", ROOT + "?status=published", null)).path("total").intValue());
        assertEquals(400, call("POST", ROOT, config("unsupported").put("kind", "shell"), true, "unknown").statusCode());
        assertEquals(400, call("POST", ROOT, config("team"), true, "reserved").statusCode());
        assertEquals(400, call("POST", ROOT, http.put("source", "ignored"), true, "extra").statusCode());
    }
}
