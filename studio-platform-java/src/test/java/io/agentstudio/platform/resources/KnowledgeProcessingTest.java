package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeModels.Ref;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Real library, membership, idempotency, parser and blob paths, controlled model and ES boundaries. */
class KnowledgeProcessingTest {
    private final KnowledgeServiceTest f = new KnowledgeServiceTest();
    private final Ref vector = new Ref(id(), 2);
    private final Ref ranker = new Ref(id(), 3);
    private final Models models = new Models();
    private final Projection projection = new Projection();
    private KnowledgeService service;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        f.service.close();
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                KnowledgePeer.local(projection, Runnable::run));
    }

    private ObjectNode settings(String revision, boolean enable) {
        var input = JSON.createObjectNode().put("revision", revision).put("shareWithTenant", enable)
                .put("multimodal", false).put("elastic", enable).put("parentChild", true);
        if (enable) {
            input.set("embedding", node(vector));
            input.set("rerank", node(ranker));
        }
        return input;
    }

    private JsonNode profile(Actor actor) throws Exception {
        var details = service.detail(actor, f.base);
        assertTrue(new ContractValidator("knowledge.v1.schema.json", "detail").valid(details));
        return details.get("processing");
    }

    private void enable() throws Exception {
        var initial = profile(f.owner);
        assertTrue(initial.path("canConfigure").asBoolean());
        assertTrue(initial.path("elasticConfigured").asBoolean());
        assertEquals(2, initial.path("models").size());
        var input = settings(initial.path("revision").asText(), true);
        String key = id();
        var saved = service.configure(f.owner, f.base, key, input);
        assertTrue(saved.path("saved").asBoolean());
        assertEquals(json(saved), json(service.configure(f.owner, f.base, key, input)));
        assertTrue(profile(f.owner).path("enabled").asBoolean());
        assertEquals("KNOWLEDGE_VERSION_CONFLICT",
                assertThrows(Failure.class, () -> service.configure(f.owner, f.base, id(), input)).getMessage());
    }

    private JsonNode search(Actor actor, String mode, String query) throws Exception {
        var results = service.test(actor, f.base, JSON.createObjectNode().put("mode", mode).put("query", query));
        assertTrue(new ContractValidator("knowledge.v1.schema.json", "searchResult").valid(results));
        assertEquals(mode, results.path("mode").asText());
        assertFalse(results.path("hits").isEmpty());
        return results.at("/hits/0");
    }

    @Test
    void uploadAndReindexPublishOncePerKeyWithoutChangingTheSourcePin() throws Exception {
        enable();
        String key = id();
        var receipt = service.upload(f.owner, f.base, key, f.file);
        String doc = receipt.get("id").asText();
        assertEquals("ready", service.detail(f.owner, f.base).at("/documents/0/indexStatus").asText());
        assertEquals(1, projection.puts);
        int embeddings = models.documentBatches;
        assertTrue(embeddings > 0);
        assertEquals(json(receipt), json(service.upload(f.owner, f.base, key, f.file)));
        assertEquals(embeddings, models.documentBatches);
        assertEquals(1, projection.puts);

        String reindex = id();
        var first = service.reindex(f.owner, f.base, doc, reindex, JSON.createObjectNode());
        assertTrue(first.path("accepted").asBoolean());
        int after = models.documentBatches;
        assertTrue(after > embeddings);
        assertEquals(json(first),
                json(service.reindex(f.owner, f.base, doc, reindex, JSON.createObjectNode())));
        assertEquals(after, models.documentBatches);
        assertEquals(2, projection.puts);
        assertTrue(service.visible(f.owner.principal(), f.pins.get(0), doc, "1"));
        assertArrayEquals(Base64.getDecoder().decode(f.file.get("contentBase64").asText()),
                service.original(f.owner, f.base, doc).content());
        assertEquals(doc, search(f.owner, "vector", "特殊型号").get("documentId").asText());
        assertEquals(1, projection.lastGenerations.size());
        assertEquals(projection.latestGeneration, projection.lastGenerations.get(0));
        assertEquals(1, projection.documents.size());
    }

    @Test
    void transientIndexReadWhileParsingRecoversWithoutRepeatingUploadOrModelWork() throws Exception {
        var pending = new ArrayDeque<Runnable>();
        var storage = new FaultingStorage();
        service.close();
        service = new KnowledgeService(f.fixture.resources, storage, null, models,
                KnowledgePeer.local(projection, pending::add));
        enable();
        service.upload(f.owner, f.base, id(), f.file);
        assertEquals(1, pending.size());
        // The original and initial index were already uploaded and verified. Only the worker's
        // read of these encrypted parts fails, first on an idle socket, then on a 503.
        storage.failures.add(new java.io.IOException(new java.io.EOFException()));
        storage.failures.add(new io.minio.errors.ServerException("unavailable", 503, ""));
        pending.remove().run();
        assertEquals("ready", service.detail(f.owner, f.base).at("/documents/0/indexStatus").asText());
        assertTrue(storage.failures.isEmpty());
        assertEquals(1, storage.indexWrites);
        assertEquals(1, models.documentBatches);
        assertEquals(1, projection.puts);
    }

    @Test
    void storageReadsRespectRetryLimitPermanentErrorsAndInterruption() throws Exception {
        var storage = new FaultingStorage();
        service.close();
        service = KnowledgePeer.create(f.fixture.resources, storage, null);
        var doc = service.upload(f.owner, f.base, id(), f.file).path("id").asText();
        org.junit.jupiter.api.function.Executable read = () -> service.original(f.owner, f.base, doc);
        storage.reads = 0;
        for (int i = 0; i < 4; i++) storage.failures.add(new java.net.SocketException("disconnect"));
        assertEquals("KNOWLEDGE_STORAGE_UNAVAILABLE", assertThrows(Failure.class, read).getMessage());
        assertEquals(3, storage.reads);
        storage.failures.clear();
        storage.failures.add(new io.minio.errors.ServerException("forbidden", 403, ""));
        assertEquals("KNOWLEDGE_STORAGE_UNAVAILABLE", assertThrows(Failure.class, read).getMessage());
        assertEquals(4, storage.reads);
        storage.failures.add(new InterruptedException());
        try {
            assertEquals("KNOWLEDGE_STORAGE_UNAVAILABLE", assertThrows(Failure.class, read).getMessage());
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(5, storage.reads);
        } finally {
            Thread.interrupted();
        }
    }

    private final class FaultingStorage implements SkillPackagesApi.Blobs {
        final Queue<Exception> failures = new ArrayDeque<>();
        int reads, indexWrites;

        public void put(String key, byte[] bytes) throws Exception {
            if (key.endsWith("/index-0.bin")) indexWrites++;
            f.fixture.api.blobs.put(key, bytes);
        }

        public byte[] get(String key) throws Exception {
            reads++;
            if (!failures.isEmpty()) throw failures.remove();
            return f.fixture.api.blobs.get(key);
        }
    }

    @Test
    void wholeTableSurvivesPreviewEncryptedStorageAndHybridRecall() throws Exception {
        enable();
        var input = JSON.createObjectNode().put("name", "codes.md")
                .put("profileRevision", profile(f.owner).path("revision").asText());
        var plan = input.putObject("processing").put("parentChild", true).put("multimodal", false);
        plan.putObject("vector");
        plan.putObject("chunking").put("mode", "paragraph").put("headingLevel",2).put("size", 5000)
                .put("parentSize", 5500).put("tableMode", "whole");
        plan.putObject("enrichment").put("chunkSummary", false).put("faq", false)
                .put("keywords", false).put("entities", false);
        String table = "| 区域 | 编号 |\n| --- | --- |\n" + "| 北京 | 000 |\n".repeat(6000) + "| 上海 | AX-700 |";
        var bytes = table.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        KnowledgeService.UploadSource source = () -> new KnowledgeService.Upload(input, bytes);
        var preview = service.preview(f.owner, f.base, source);
        assertEquals(1, preview.path("chunkCount").asInt());
        assertEquals(table, preview.at("/chunks/0/text").asText());
        service.upload(f.owner, f.base, id(), source);
        assertEquals("ready", service.detail(f.owner, f.base).at("/documents/0/indexStatus").asText());
        var hit = search(f.owner, "hybrid", "AX-700").path("chunk");
        assertTrue(hit.path("table").asBoolean());
        assertFalse(hit.has("parentText"));
        assertEquals(table, hit.path("text").asText());
        assertTrue(hit.path("matchStart").asInt() > 0);
        assertTrue(hit.path("matchLength").asInt() <= 5000);
        assertEquals(1, projection.puts);
    }

    @Test
    void pureVectorAndHybridPreserveEvidenceAndRerankBySourceIndex() throws Exception {
        enable();
        String first = service.upload(f.owner, f.base, id(), f.file).get("id").asText();
        var extra = f.file.deepCopy().put("name", "保修说明.txt")
                .put("contentBase64", Base64.getEncoder().encodeToString(
                        "AX-700 支持延长保修。".getBytes(StandardCharsets.UTF_8)));
        String second = service.upload(f.owner, f.base, id(), extra).get("id").asText();
        var semantic = search(f.owner, "vector", "特殊型号");
        assertTrue(semantic.path("vectorRank").asInt() > 0);
        assertTrue(semantic.path("vectorScore").asDouble() > 0);
        assertEquals(first, semantic.get("documentId").asText());
        assertFalse(semantic.has("rerankScore"));
        assertFalse(semantic.has("elasticRank"));
        assertEquals(0, semantic.path("lexicalRank").asInt());
        assertTrue(models.queries > 0);
        int previous = models.reranks;
        var hybrid = search(f.owner, "hybrid", "AX-700");
        assertEquals(second, hybrid.get("documentId").asText());
        assertFalse(hybrid.has("rrfScore"));
        assertTrue(hybrid.path("fusionScore").asDouble() > 0);
        assertTrue(hybrid.path("vectorRank").asInt() > 0);
        assertTrue(hybrid.path("elasticRank").asInt() > 0);
        assertEquals(0.98, hybrid.path("rerankScore").asDouble(), 1e-6);
        assertEquals(0.98, hybrid.path("score").asDouble(), 1e-6);
        assertTrue(hybrid.at("/chunk/parentText").asText().contains("延长保修"));
        assertTrue(models.reranks > previous);
        assertTrue(models.lastCandidates >= 2);
        assertEquals(2, projection.lastGenerations.size());
        assertEquals(service.document(f.owner, f.base, second).at("/chunks/0/text"),
                hybrid.at("/chunk/text"));
        service.delete(f.owner, f.base, first, id());
        assertEquals(second, search(f.owner, "vector", "特殊型号").path("documentId").asText());
        assertEquals(1, projection.lastGenerations.size());
    }

    @Test
    void grantsAllowSearchButNoConfigurationAndRevocationStopsModelUse() throws Exception {
        var invalid = settings("0", true);
        invalid.set("embedding", node(new Ref(id(), 1)));
        assertEquals("KNOWLEDGE_MODEL_UNAVAILABLE",
                assertThrows(Failure.class, () -> service.configure(f.owner, f.base, id(), invalid)).getMessage());
        invalid.set("embedding", node(ranker));
        assertEquals("KNOWLEDGE_MODEL_UNAVAILABLE",
                assertThrows(Failure.class, () -> service.configure(f.owner, f.base, id(), invalid)).getMessage());
        assertFalse(profile(f.owner).path("enabled").asBoolean());
        enable();
        String doc = service.upload(f.owner, f.base, id(), f.file).get("id").asText();
        var reader = reader();
        var visible = profile(reader);
        assertFalse(visible.path("canConfigure").asBoolean(true));
        assertTrue(visible.path("models").isEmpty());
        assertFalse(visible.toString().contains(vector.id()));
        var disable = settings(profile(f.owner).get("revision").asText(), false);
        assertEquals("KNOWLEDGE_OWNER_REQUIRED",
                assertThrows(Failure.class, () -> service.configure(reader, f.base, id(), disable)).getMessage());
        assertEquals("KNOWLEDGE_OWNER_REQUIRED",
                assertThrows(Failure.class, () -> service.reindex(reader, f.base, doc, id(),
                        JSON.createObjectNode())).getMessage());
        assertEquals(doc, search(reader, "vector", "特殊型号").path("documentId").asText());
        assertFalse(service.search(reader.principal(), f.pins, "AX-700").isEmpty());
        int queries = models.queries, reranks = models.reranks, searches = projection.searches;
        service.configure(f.owner, f.base, id(), disable);
        assertFalse(profile(f.owner).path("enabled").asBoolean());
        assertFalse(service.search(reader.principal(), f.pins, "AX-700").isEmpty());
        var revoked = service.test(reader, f.base, JSON.createObjectNode()
                .put("query", "特殊型号").put("mode", "vector"));
        assertTrue(revoked.path("hits").isEmpty());
        assertEquals("KNOWLEDGE_MODEL_UNAVAILABLE", revoked.at("/warnings/0").asText());
        assertEquals(queries, models.queries);
        assertEquals(reranks, models.reranks);
        assertEquals(searches, projection.searches);
    }

    @Test
    void elasticFailureFallsBackToTheAuthorizedStoredVectors() throws Exception {
        enable();
        var doc = service.upload(f.owner, f.base, id(), f.file).get("id").asText();
        projection.unavailable = true;
        var result = service.test(f.owner, f.base, JSON.createObjectNode().put("mode", "vector")
                .put("query", "特殊型号"));
        assertEquals(doc, result.at("/hits/0/documentId").asText());
        assertEquals(1, result.at("/hits/0/vectorRank").asInt());
        assertEquals("KNOWLEDGE_ES_UNAVAILABLE", result.at("/warnings/0").asText());
    }

    @Test
    void disablingGrantWhileAnImportIsQueuedPreventsModelAndIndexWrites() throws Exception {
        var pending = new ArrayDeque<Runnable>();
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                KnowledgePeer.local(projection, pending::add));
        enable();
        service.upload(f.owner, f.base, id(), f.file);
        assertEquals(1, pending.size());
        assertEquals("pending", service.detail(f.owner, f.base).at("/documents/0/indexStatus").asText());
        var disable = settings(profile(f.owner).get("revision").asText(), false);
        service.configure(f.owner, f.base, id(), disable);
        pending.remove().run();
        assertEquals(0, models.documentBatches);
        assertEquals(0, projection.puts);
        assertEquals("unconfigured", service.detail(f.owner, f.base).at("/documents/0/indexStatus").asText());
    }

    @Test
    void failedBuildCanBeRestartedOnceFromTheTaskWithoutReplacingItsSource() throws Exception {
        var pending = new ArrayDeque<Runnable>();
        var peer = KnowledgePeer.local(projection, pending::add);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                (action,actor,body,callback) -> {
                    if (action.equals("build") && first.getAndSet(false)) {
                        // A terminal callback can arrive before the build acknowledgement.
                        callback.call("fail", JSON.createObjectNode().put("error","KNOWLEDGE_VERSION_CONFLICT"));
                        return JSON.createObjectNode().put("accepted",true).put("workerId",id());
                    }
                    return peer.invoke(action,actor,body,callback);
                });
        enable();
        var file = service.upload(f.owner,f.base,id(),f.file).get("id").asText();
        var select = JSON.createObjectNode().put("baseId",f.base).put("id",file);
        var row = service.activity(f.owner,"tasks",JSON.createObjectNode().put("status","failed")).at("/items/0");
        var task = service.activity(f.owner,"tasks",select);
        assertEquals("failed",task.path("status").asText());
        assertTrue(task.path("canRetry").asBoolean());
        var warnings = service.test(f.owner,f.base,JSON.createObjectNode().put("query","AX-700").put("mode","hybrid")).path("warnings");
        assertTrue(warnings.toString().contains("KNOWLEDGE_RECALL_FAILED_DOCUMENT"));
        assertFalse(warnings.toString().contains("KNOWLEDGE_REINDEX_REQUIRED"));
        assertEquals(row.get("generation"), task.get("generation"));
        assertEquals(row.get("revision"), task.get("revision"));
        var retry = JSON.createObjectNode().put("generation",row.get("generation").asText())
                .put("revision",row.get("revision").asText());
        var member = reader();
        assertFalse(service.activity(member,"tasks",select).path("canRetry").asBoolean());
        assertEquals(403, assertThrows(Failure.class,()->service.resume(member,f.base,file,id(),retry)).status);
        assertEquals(409, assertThrows(Failure.class,()->service.resume(f.owner,f.base,file,id(),
                retry.deepCopy().put("generation",id()))).status);
        assertTrue(pending.isEmpty());
        var key = id();
        assertTrue(service.resume(f.owner,f.base,file,key,retry).path("accepted").asBoolean());
        service.resume(f.owner,f.base,file,key,retry);
        assertEquals(409, assertThrows(Failure.class,()->service.resume(f.owner,f.base,file,id(),retry)).status);
        assertEquals(1,pending.size());
        var waiting = service.activity(f.owner,"tasks",select);
        assertEquals("pending",waiting.path("status").asText());
        assertFalse(waiting.has("error"));
        assertNotEquals(task.get("generation"),waiting.get("generation"));
        pending.remove().run();
        var done = service.activity(f.owner,"tasks",select);
        assertEquals("ready",done.path("status").asText());
        assertEquals(task.at("/document/revision"),done.at("/document/revision"));
        assertEquals(1,projection.puts);
        assertEquals(file,search(f.owner,"vector","特殊型号").get("documentId").asText());
    }

    @Test
    void interruptedVectorBuildWaitsForOwnerAndResumesAtIndexExactlyOnce() throws Exception {
        var peer = KnowledgePeer.local(projection, Runnable::run);
        class Stopped extends Error {}
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                (action,actor,body,callback) -> peer.invoke(action, actor, body,
                        !action.equals("build") ? callback : (op, data) -> {
                            var result = callback.call(op,data);
                            if (op.equals("write-vectors")) throw new Stopped();
                            return result;
                        }));
        enable();
        assertThrows(Stopped.class, () -> service.upload(f.owner,f.base,id(),f.file));
        int batches = models.documentBatches;
        assertTrue(batches > 0);
        assertEquals(0,projection.puts);
        service.close();
        // Replace the platform only. Processing state and encrypted files survive a lost callback.
        service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models, peer);
        var paused = service.activity(f.owner,"tasks",JSON.createObjectNode().put("status","paused")).at("/items/0");
        String file = paused.path("id").asText();
        assertFalse(file.isBlank());
        assertEquals("paused", service.detail(f.owner,f.base).at("/documents/0/indexStatus").asText());
        var select = JSON.createObjectNode().put("baseId",f.base).put("id",file);
        var task = service.activity(f.owner,"tasks",select);
        assertEquals("index",task.path("nextStage").asText());
        var resume = JSON.createObjectNode().put("generation",task.get("generation").asText())
                .put("revision",task.get("revision").asText());
        var member = reader();
        assertFalse(service.activity(member,"tasks",select).path("canResume").asBoolean());
        assertThrows(Failure.class,()->service.resume(member,f.base,file,id(),resume));
        String key = id();
        assertTrue(service.resume(f.owner,f.base,file,key,resume).path("accepted").asBoolean());
        service.resume(f.owner,f.base,file,key,resume);
        assertThrows(Failure.class,()->service.resume(f.owner,f.base,file,id(),resume));
        assertEquals(batches,models.documentBatches);
        assertEquals(1,projection.puts);
        assertEquals(task.get("generation"),service.activity(f.owner,"tasks",select).get("generation"));
        assertEquals("ready",service.detail(f.owner,f.base).at("/documents/0/indexStatus").asText());
    }

    @Test
    void restartingWorkerLeavesQueuedBuildPausedAndRejectsOldAttempt() throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var worker = new java.util.concurrent.atomic.AtomicReference<>(KnowledgePeer.local(projection,queue::add));
        service = new KnowledgeService(f.fixture.resources,f.fixture.api.blobs,null,models,
                (action,actor,body,callback)->worker.get().invoke(action,actor,body,callback));
        enable();
        var file = service.upload(f.owner,f.base,id(),f.file).get("id").asText();
        var select = JSON.createObjectNode().put("baseId",f.base).put("id",file);
        assertEquals("pending",service.activity(f.owner,"tasks",select).path("status").asText());
        worker.set(KnowledgePeer.local(projection,queue::add));
        var paused = service.activity(f.owner,"tasks",select);
        assertEquals("paused",paused.path("status").asText());
        assertEquals(0,models.documentBatches);
        var resume = JSON.createObjectNode().put("generation",paused.get("generation").asText())
                .put("revision",paused.get("revision").asText());
        service.resume(f.owner,f.base,file,id(),resume);
        queue.removeFirst().run();
        assertEquals(0,models.documentBatches);
        assertEquals("pending",service.activity(f.owner,"tasks",select).path("status").asText());
        var tune = JSON.createObjectNode().put("profileRevision",profile(f.owner).path("revision").asText());
        tune.putObject("retrieval").put("bm25Min",0.55);
        service.saveRetrieval(f.owner,f.base,id(),tune);
        queue.removeFirst().run();
        assertEquals(1,projection.puts);
        assertEquals("ready", service.activity(f.owner,"tasks",select).path("status").asText());
    }

    private Actor reader() throws Exception {
        var user = new Accounts(f.fixture.db, true)
                .bootstrap("19900000809", "Controlled-kb-2026", "Reader").get("userId");
        f.fixture.db.tx(c -> {
            update(c, "INSERT INTO studio_org_tenant_member_view"
                            + " (tenant_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                    f.owner.tenantId(), user);
            return update(c, "INSERT INTO studio_org_space_member_view"
                            + " (space_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                    f.owner.spaceId(), user);
        });
        return new Actor(user, f.owner.spaceId(), f.owner.tenantId(), "member", "member", false,
                "", "Reader", "", "");
    }

    private final class Models implements KnowledgeModels {
        int documentBatches, queries, reranks, lastCandidates;

        public List<Option> options(Actor actor) {
            if (!actor.principal().equals(f.owner.principal())) return List.of();
            return List.of(new Option(vector.id(), vector.version(), "文本向量", true, false, false, false),
                    new Option(ranker.id(), ranker.version(), "精排", false, true, false, false));
        }

        public List<float[]> embed(Actor actor, Ref ref, List<Input> batch, boolean query) {
            assertEquals(f.owner.principal(), actor.principal());
            assertEquals(vector, ref);
            assertFalse(batch.isEmpty());
            assertTrue(batch.size() <= 10);
            if (query) queries++;
            else documentBatches++;
            var result = new ArrayList<float[]>();
            for (var input : batch) {
                assertFalse(input.text().isBlank());
                assertTrue(input.imageDataUrl().isEmpty());
                result.add(input.text().contains("延长保修") ? new float[] {0.8f, 0.6f}
                        : new float[] {1, 0});
            }
            return result;
        }

        public double[] rerank(Actor actor, Ref ref, String query, List<String> passages) {
            assertEquals(f.owner.principal(), actor.principal());
            assertEquals(ranker, ref);
            reranks++;
            lastCandidates = passages.size();
            return passages.stream().mapToDouble(text -> text.contains("延长保修") ? 0.98 : 0.1).toArray();
        }

        public String describe(Actor actor, Ref ref, String image) {
            throw new AssertionError("Text should not invoke vision");
        }
    }

    @Test
    void scopedActivityUsesExistingProgressAndEncryptedSearchSnapshot() throws Exception {
        enable();
        String doc = service.upload(f.owner, f.base, id(), f.file).path("id").asText();
        var tasks = service.activity(f.owner, "tasks", JSON.createObjectNode().put("status","ready"));
        assertEquals(doc,tasks.at("/items/0/id").asText());
        var request = JSON.createObjectNode().put("id",doc).put("baseId",f.base);
        var detail = service.activity(f.owner,"tasks",request);
        assertEquals("pending",detail.at("/steps/0/stage").asText());
        assertTrue(detail.path("steps").size()>=3);
        assertEquals(0,service.activity(f.owner,"tasks",JSON.createObjectNode().put("text","no-such-document"))
                .path("items").size());
        service.reindex(f.owner, f.base, doc, id(), JSON.createObjectNode());
        var second = service.activity(f.owner,"tasks",request);
        assertNotEquals(detail.get("generation"),second.get("generation"));
        assertEquals(detail.path("steps").size(),second.path("steps").size());

        var search = service.test(f.owner,f.base,JSON.createObjectNode().put("query","AX-700").put("mode","hybrid"));
        assertFalse(search.has("_trace"));
        var stored = projection.records.poll(3, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(stored);
        assertFalse(stored.toString().contains("AX-700"));
        projection.record = stored;
        var filter = JSON.createObjectNode().put("month",stored.path("month").asText());
        var page = service.activity(f.owner,"recalls",filter);
        assertEquals("AX-700",page.at("/items/0/query").asText());
        assertFalse(page.at("/items/0").has("hits"));
        var round = service.activity(f.owner,"recalls",filter.put("id",stored.path("id").asText()).put("baseId",f.base));
        assertEquals("test",round.path("source").asText());
        assertEquals("AX-700",round.at("/trace/rounds/0/term").asText());
        assertEquals(doc,round.at("/hits/0/documentId").asText());
        assertFalse(round.at("/hits/0/chunk/text").asText().isEmpty());
        assertThrows(RuntimeException.class, () -> service.activity(f.owner,"recalls",filter.put("baseId",id())));
        assertThrows(RuntimeException.class, () -> service.activity(f.owner,"tasks",JSON.createObjectNode().put("tenantId","other")));
        service.close();
    }

    private final class Projection implements KnowledgeElastic {
        final java.util.concurrent.LinkedBlockingQueue<JsonNode> records = new java.util.concurrent.LinkedBlockingQueue<>();
        JsonNode record;
        @Override public JsonNode journal(String tenant, String space, boolean write, JsonNode data) {
            if (write) {
                records.add(data.deepCopy());
                return JSON.createObjectNode().put("saved",true);
            }
            var out = JSON.createObjectNode();
            out.putArray("items").add(record);
            return out;
        }

        private final Map<String, List<Item>> documents = new LinkedHashMap<>();
        private int puts, searches;
        private boolean unavailable;
        private List<String> lastGenerations = List.of();
        private String latestGeneration;

        public boolean configured() {
            return true;
        }

        public void put(Scope scope, String generation, List<Item> items) {
            assertEquals(f.owner.tenantId(), scope.tenantId());
            assertEquals(f.base, scope.baseId());
            assertFalse(items.isEmpty());
            assertNull(documents.putIfAbsent(generation, List.copyOf(items)));
            latestGeneration = generation;
            puts++;
        }

        public Results search(Scope scope, List<String> generations, String query, float[] vector, int limit) {
            assertEquals(f.owner.tenantId(), scope.tenantId());
            assertEquals(f.base, scope.baseId());
            assertFalse(generations.isEmpty());
            searches++;
            if (unavailable) throw new IllegalStateException("Controlled outage");
            lastGenerations = List.copyOf(generations);
            var lexical = new ArrayList<Match>();
            var semantic = new ArrayList<Match>();
            // Simulate out-of-scope and malformed matches from a stale external index.
            semantic.add(new Match(id(), 0, 1));
            semantic.add(new Match(generations.get(0), Integer.MAX_VALUE, 1));
            for (var generation : generations) {
                assertTrue(documents.containsKey(generation));
                for (var item : documents.get(generation)) {
                    if (!query.isBlank() && item.text().contains(query))
                        lexical.add(new Match(generation, item.chunkIndex(), 2.3));
                    if (vector != null)
                        semantic.add(new Match(generation, item.chunkIndex(), item.vector()[0]));
                }
            }
            semantic.sort(Comparator.comparingDouble(Match::score).reversed());
            return new Results(lexical, semantic);
        }

        public void remove(Scope scope, String generation) {
            documents.remove(generation);
        }
    }
}
