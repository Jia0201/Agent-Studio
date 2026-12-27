package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.UserModelDefaults;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

class DeploymentDirectoryTest {
    private static final ContractValidator PAGE =
            new ContractValidator("deployment-directory.v1.schema.json");
    private static final String PATH = "/api/deployments";
    private final WorkspaceHttpApiTest http = new WorkspaceHttpApiTest();

    @BeforeEach
    void start() throws Exception {
        http.setup();
    }

    @AfterEach
    void stop() {
        http.stop();
    }

    private JsonNode page(String query) throws Exception {
        var response = http.send("GET", PATH + "?" + query, null, null, null);
        var result = http.body(200, response);
        assertTrue(PAGE.valid(result));
        assertFalse(response.body().contains("controlled-directory"));
        assertFalse(response.body().contains("ciphertext"));
        return result;
    }

    private String seed(int count) throws Exception {
        var fixture = http.fixture;
        var owner = fixture.owner;
        var resources = fixture.resources;
        return fixture.db.tx(c -> {
            String provider = resources.save(c, owner, "provider", null,
                    JSON.createObjectNode().put("name", "Example Provider").put("enabled", true)
                            .put("protocol", "openai").put("baseUrl", "https://provider.invalid/v1"),
                    null).path("id").asText();
            String key = resources.createCredential(c, owner, provider, "test", "controlled-directory")
                    .path("id").asText();
            String id = null;
            for (int i = 1; i <= count; i++) {
                var model = JSON.createObjectNode().put("providerId", provider).put("credentialId", key)
                        .put("name", i == 1 ? "100%_!" : "Model " + i).put("enabled", true);
                ObjectNode config = model.putObject("config").put("model", "engine-" + i);
                var ops = config.putObject("capabilities").putArray("operations");
                if (i == 1) {
                    ops.add("asr");
                    config.putObject("endpointConfig").putObject("chat")
                            .put("addressMode", "model-base").put("baseUrlOverride", "https://custom.invalid");
                } else if (i == 2) {
                    ops.add("tts").add("asr");
                    config.putObject("endpointConfig").putObject("chat")
                            .put("addressMode", "full-url").put("requestUrl", "https://full.invalid/v1/responses");
                } else {
                    ops.add("chat");
                    if (i == 3) ops.add("embedding");
                    if (i == 4) ops.add("rerank");
                }
                id = resources.save(c, owner, "deployment", null, model, null).path("id").asText();
            }
            return id;
        });
    }

    @Test
    void consistentOrderAndDefaultAcrossPagesAndLegacyList() throws Exception {
        String id = seed(14);
        var owner = http.fixture.owner;
        new UserModelDefaults(http.fixture.db).set(
                new WorkspacePrincipal(owner.tenantId(), owner.spaceId(), owner.userId()), id);
        var legacy = http.body(200, http.send("GET", PATH, null, null, null));
        assertTrue(legacy.isArray());
        var first = page("page=1&pageSize=12&search=&capability=");
        assertEquals(14, first.path("total").asInt());
        assertEquals(12, first.path("items").size());
        assertEquals(id, first.at("/items/0/id").asText());
        assertTrue(first.at("/items/0/available").asBoolean());
        var second = page("page=2");
        assertEquals(12, second.path("pageSize").asInt());
        assertEquals(2, second.path("items").size());
        var joined = JSON.createArrayNode().addAll((com.fasterxml.jackson.databind.node.ArrayNode) first.path("items"))
                .addAll((com.fasterxml.jackson.databind.node.ArrayNode) second.path("items"));
        assertEquals(legacy, joined);
        var overflow = page("page=3");
        assertEquals(14, overflow.path("total").asInt());
        assertEquals(3, overflow.path("page").asInt());
        assertTrue(overflow.path("items").isEmpty());
        assertEquals(10, page("pageSize=10").path("items").size());
        for (int size : List.of(20, 50, 100))
            assertEquals(legacy, page("pageSize=" + size).path("items"));
        assertEquals(14, page("pageSize=24").path("items").size());
        assertEquals(14, page("pageSize=48").path("items").size());
    }

    @Test
    void filtersBeforePagingWithLiteralSearchAndEffectiveAddress() throws Exception {
        seed(14);
        assertEquals(12, page("capability=chat").path("total").asInt());
        assertEquals(2, page("capability=tts").path("total").asInt());
        assertEquals(1, page("capability=embedding&search=Embed").path("total").asInt());
        assertEquals(1, page("capability=rerank&search=Re%20Rank").path("total").asInt());
        assertEquals(12, page("search=Text").path("total").asInt());
        assertEquals(1, page("search=%25_%21").path("total").asInt());
        assertEquals(14, page("search=EXAMPLE%20provider").path("total").asInt());
        assertEquals(12, page("search=provider.invalid").path("total").asInt());
        assertEquals(1, page("capability=tts&search=custom.invalid").path("total").asInt());
        assertEquals(1, page("search=full.invalid").path("total").asInt());
        assertEquals(0, page("search=responses").path("total").asInt());
        assertEquals("Model 14", page("search=%20ENGINE-14%20").at("/items/0/name").asText());
        assertEquals(0, page("capability=image-edit").path("total").asInt());
    }

    @Test
    void excludesOtherOwnersSpacesTenantsAndDeletedModelsAndTheirDependencies() throws Exception {
        seed(5);
        var all = page("page=1").path("items");
        http.fixture.db.tx(c -> {
            int i = 0;
            for (String column : List.of("owner_id", "space_id", "tenant_id")) {
                update(c, "UPDATE studio_res_item_view SET " + column + "=? WHERE id=?",
                        "other", all.get(i++).path("id").asText());
            }
            update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", all.get(3).path("id").asText());
            update(c, "UPDATE studio_res_item_view SET owner_id=? WHERE kind IN ('provider','credential')", "other");
            return null;
        });
        var remaining = page("page=1");
        assertEquals(1, remaining.path("total").asInt());
        assertEquals(all.get(4).path("id"), remaining.at("/items/0/id"));
        assertEquals("", remaining.at("/items/0/sourceName").asText());
        assertFalse(remaining.at("/items/0/available").asBoolean());
        assertFalse(remaining.at("/items/0/apiKeyConfigured").asBoolean());
        assertEquals(0, page("search=provider.invalid").path("total").asInt());
    }

    @Test
    void rejectsAnonymousAndInvalidFiltersAndSupportsAnEmptyDirectory() throws Exception {
        http.body(401, http.request(http.anonymous, "GET", PATH + "?page=2", null, null, null, null));
        for (String bad : List.of("page=0", "page=-1", "page=01", "page=100001", "pageSize=13",
                "capability=asr", "capability=all", "userId=other", "search=" + "a".repeat(121))) {
            var response = http.send("GET", PATH + "?" + bad, null, null, null);
            http.body(400, response);
            assertTrue(response.body().contains("INVALID_DEPLOYMENT_LIST_QUERY"));
        }
        assertEquals(0, page("page=1").path("total").asInt());
        assertEquals(0, page("page=100000").path("total").asInt());
    }
}
