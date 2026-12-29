package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeSummaryTest {
    private final KnowledgeServiceTest f = new KnowledgeServiceTest();
    private final String embedding = id(), chat = id();
    private final List<String> summaries = new ArrayList<>(), queries = new ArrayList<>();
    private KnowledgeService service;
    private boolean failSummary;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        f.service.close();
        var models = new KnowledgeModels() {
            public List<Option> options(Actor actor) {
                return List.of(new Option(embedding, 2, "向量", true, false, false, false, false),
                        new Option(chat, 1, "文本", false, false, false, false, true));
            }

            public String generate(Actor actor, Ref model, String prompt) {
                assertEquals(f.owner.principal(), actor.principal());
                assertEquals(new Ref(chat, 1), model);
                if (prompt.contains("\"expansions\"")) {
                    assertTrue(prompt.contains("\"rewrite\""));
                    queries.add(prompt);
                    return "{\"rewrite\":\"\",\"expansions\":[]}";
                }
                if (prompt.contains("\"queries\"")) {
                    queries.add(prompt);
                    return "{\"intent\":\"期限\",\"queries\":[]}";
                }
                assertTrue(prompt.contains("\"documents\""));
                summaries.add(prompt);
                if (failSummary) throw new IllegalStateException("unavailable");
                return prompt.contains("保修卡") ? "{\"summary\":\"售后退货和延保凭证\"}" : "{\"summary\":\"售后退货期限\"}";
            }

            public List<float[]> embed(Actor actor, Ref model, List<Input> inputs, boolean query) {
                assertEquals(embedding, model.id());
                return inputs.stream().map(input -> new float[] {1, 0}).toList();
            }
            public double[] rerank(Actor actor, Ref ref, String query, List<String> passages) { throw new AssertionError(); }
            public String describe(Actor actor, Ref ref, String image) { throw new AssertionError(); }
        };
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                KnowledgePeer.local(KnowledgeElastic.platform(java.util.Map.of()), Runnable::run));
    }

    @AfterEach void close() { service.close(); }

    private ObjectNode settings(String revision) {
        var config = JSON.createObjectNode().put("revision", revision).put("shareWithTenant", true)
                .put("elastic", false).put("multimodal", false).put("parentChild", false);
        config.putObject("embedding").put("id", embedding).put("version", 2);
        return config;
    }

    private JsonNode profile() throws Exception {
        var detail = service.detail(f.owner, f.base);
        assertTrue(new ContractValidator("knowledge.v1.schema.json", "detail").valid(detail));
        return detail.get("processing");
    }

    private String addWarranty() throws Exception {
        var file = JSON.createObjectNode().put("name", "延保.txt")
                .put("contentBase64", Base64.getEncoder().encodeToString("保修卡可以延长保修。".getBytes(StandardCharsets.UTF_8)));
        return service.upload(f.owner, f.base, id(), file).path("id").asText();
    }

    @Test
    void trialCanEnableQueryProcessingWithoutChangingTheIndexOrSavedProfile() throws Exception {
        var config = settings("0");
        config.putObject("enrichment").put("queryRewrite",false).put("queryExpand",false);
        service.configure(f.owner,f.base,id(),config);
        service.upload(f.owner,f.base,id(),f.file);
        var before = service.detail(f.owner,f.base);
        var changes = JSON.createObjectNode().put("profileRevision","1");
        var settings = changes.putObject("queryProcessing").put("queryRewrite",true).put("queryExpand",true)
                .put("queryDecompose",false).put("semanticConfirm",false);
        var pin = settings.putObject("generation").put("id",chat).put("version",2);
        assertThrows(RuntimeException.class, () -> service.test(f.owner,f.base,changes.deepCopy().put("query","退货")));
        assertTrue(queries.isEmpty());
        pin.put("version",1);
        service.test(f.owner,f.base,changes.deepCopy().put("query","退货"));
        assertEquals(1,queries.size());
        assertTrue(queries.get(0).contains("\"expansions\""));
        assertEquals(before.get("processing"), profile());
        service.test(f.owner,f.base,JSON.createObjectNode().put("query","退货"));
        assertEquals(1,queries.size());
        service.saveRetrieval(f.owner,f.base,id(),changes);
        assertTrue(profile().at("/enrichment/queryExpand").asBoolean());
        assertEquals(before.at("/documents/0/chunkRevision"),service.detail(f.owner,f.base).at("/documents/0/chunkRevision"));
        service.test(f.owner,f.base,JSON.createObjectNode().put("query","退货"));
        assertEquals(2,queries.size());
        assertThrows(RuntimeException.class, () -> service.test(f.owner,f.base,changes.deepCopy().put("query","退货")));
    }

    @Test
    void publicationRefreshesBothQueryStagesAndNeverQuotesTheSummary() throws Exception {
        assertTrue(profile().path("autoQuerySupported").asBoolean());
        assertEquals(chat, profile().at("/generation/id").asText());
        assertTrue(profile().at("/enrichment/queryRewrite").asBoolean());
        assertTrue(profile().at("/enrichment/queryExpand").asBoolean());
        service.configure(f.owner, f.base, id(), settings("0"));
        assertEquals("auto", profile().at("/enrichment/queryPolicy/rewrite").asText());
        String key = id();
        String first = service.upload(f.owner, f.base, key, f.file).get("id").asText();
        service.upload(f.owner, f.base, key, f.file);
        assertEquals(1, summaries.size());
        assertEquals("售后退货期限", profile().path("librarySummary").asText());
        String second = addWarranty();
        assertEquals(2, summaries.size());
        assertTrue(summaries.get(1).contains("AX-700"));
        assertTrue(summaries.get(1).contains("保修卡"));
        assertEquals("售后退货和延保凭证", profile().path("librarySummary").asText());
        var request = JSON.createObjectNode().put("query", "退货").put("previousQuestion", "定制商品呢");
        var test = service.test(f.owner, f.base, request);
        assertEquals(1, queries.size());
        assertTrue(queries.get(0).contains("定制商品呢"));
        assertFalse(test.has("queryVariants"), "Empty automatic rewrite must not append the previous question");
        assertFalse(test.path("hits").isEmpty());
        assertFalse(test.toString().contains("延保凭证"));
        var hits = service.search(f.owner.principal(), f.pins, "退货");
        assertFalse(hits.isEmpty());
        assertFalse(hits.toString().contains("延保凭证"));
        assertEquals(2, queries.size());
        for (String prompt : queries) assertTrue(prompt.contains("售后退货和延保凭证"));
        assertEquals(2, summaries.size());
        queries.clear();
        request.putArray("documentIds").add(first);
        service.test(f.owner, f.base, request);
        assertEquals(1, queries.size());
        for (String prompt : queries) {
            assertFalse(prompt.contains("延保凭证") || prompt.contains("保修卡"));
            // The filtered scope exactly matches the first published summary.
            assertTrue(prompt.contains("售后退货期限"));
        }
        service.delete(f.owner, f.base, second, id());
        assertEquals("售后退货期限", profile().path("librarySummary").asText());
        assertEquals("1", profile().path("revision").asText());
    }

    @Test
    void noOptInForUnconfiguredOldLibraryAndDisabledSwitchesSurviveUploads() throws Exception {
        var saved = f.fixture.resources.db.tx(c -> f.fixture.resources.save(c, f.owner, "knowledge-base", null,
                JSON.createObjectNode().put("name","旧库").put("visibility","tenant"), null));
        f.base = saved.path("id").asText();
        assertFalse(profile().has("generation"));
        service.configure(f.owner, f.base, id(), settings("0"));
        assertFalse(profile().at("/enrichment/queryExpand").asBoolean());
        service.upload(f.owner, f.base, id(), f.file);
        assertTrue(summaries.isEmpty());
        var config = settings("1");
        config.putObject("generation").put("id",chat).put("version",1);
        config.putObject("enrichment").put("queryRewrite",false).put("queryExpand",true);
        service.configure(f.owner, f.base, id(), config);
        service.test(f.owner, f.base, JSON.createObjectNode().put("query","退货"));
        assertEquals(1, queries.size());
        assertTrue(queries.get(0).contains("\"queries\""));
        assertFalse(queries.get(0).contains("\"expansions\""));
        assertTrue(queries.get(0).contains("AX-700"));
        failSummary = true;
        var doc = addWarranty();
        assertEquals("ready", service.document(f.owner, f.base, doc).at("/document/indexStatus").asText());
        assertFalse(profile().at("/enrichment/queryRewrite").asBoolean());
        assertTrue(profile().path("librarySummary").asText().contains("保修卡"));
        var result = service.test(f.owner, f.base, JSON.createObjectNode().put("query","退货"));
        assertFalse(result.path("hits").isEmpty());
        assertEquals(2, queries.size());
        assertTrue(queries.get(1).contains("保修卡"));
    }
}
