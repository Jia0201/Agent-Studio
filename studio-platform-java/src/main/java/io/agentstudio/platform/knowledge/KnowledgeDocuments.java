package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeFiles.Chunk;
import io.agentstudio.platform.knowledge.KnowledgeStore.Base;
import io.agentstudio.platform.knowledge.KnowledgeStore.Doc;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Parse and stage encrypted files outside the database lock. One version transaction publishes a revision. */
final class KnowledgeDocuments {
    private final KnowledgeStore store;
    private final KnowledgeFiles files;
    private final KnowledgeProcessing processing;
    private final KnowledgeProtocol.Client<WorkspacePrincipal> client;

    KnowledgeDocuments(KnowledgeStore store, KnowledgeFiles files, KnowledgeProcessing processing,
            KnowledgeProtocol.Client<WorkspacePrincipal> client) {
        this.store = store;
        this.files = files;
        this.processing = processing;
        this.client = client;
    }

    record Parsed(JsonNode stats, List<Chunk> chunks, ObjectNode chunking) {
        ObjectNode preview() {
            var output = JSON.createObjectNode().put("chunkCount", chunks.size())
                    .put("chunkMode", chunking.path("mode").asText("auto"));
            output.set("chunks", JSON.valueToTree(chunks.subList(0, Math.min(8, chunks.size()))));
            return output;
        }

        void describe(ObjectNode data, byte[] encoded) {
            data.put("indexBytes", encoded.length).put("chunkCount", chunks.size())
                    .put("parsedMode", chunking.path("mode").asText("auto"));
            data.set("parsedWith", chunking);
            if (stats.has("parentStarts")) data.set("parentStarts", stats.get("parentStarts"));
            else if (!data.path("manual").asBoolean() || "semantic".equals(data.path("parsedMode").asText()))
                data.remove("parentStarts");
            for (String field : List.of("terms", "postings", "normalizedLength")) data.set(field, stats.path(field));
            if (!stats.path("mimeType").asText().isEmpty()) data.set("mimeType", stats.get("mimeType"));
        }
    }

    Parsed parse(Actor actor, Base base, JsonNode metadata, byte[] binary, List<Chunk> edited) throws Exception {
        var chunking = KnowledgePolicy.chunking(base.profile(), metadata);
        if (chunking.path("mode").asText().equals("semantic") && !base.profile().path("enabled").asBoolean())
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        var payload = JSON.createObjectNode().put("name", metadata.path("name").asText());
        if (edited == null) payload.put("content", binary);
        else payload.set("chunks", JSON.valueToTree(edited));
        payload.set("chunking", chunking);
        if (metadata.at("/processing/parentChild").asBoolean()) payload.put("parentChild", true);
        var stats = client.invoke("parse", actor.principal(), payload, null);
        if (!stats.path("chunks").isArray() || stats.path("chunks").isEmpty()
                || stats.path("chunks").size() > 2048
                || !Set.of("", "image/png", "image/jpeg").contains(stats.path("mimeType").asText()))
            throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
        for (String metric : List.of("terms", "postings", "normalizedLength"))
            if (stats.path(metric).asInt(-1) < 0) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
        var chunks = List.of(JSON.treeToValue(stats.path("chunks"), Chunk[].class));
        for (int i = 0; i < chunks.size(); i++)
            if (chunks.get(i).index() != i) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
        return new Parsed(stats, chunks, chunking);
    }

    JsonNode revise(Actor actor, String id, String docId, String key, JsonNode input, Integer edit) throws Exception {
        var snapshot = store.snapshot(actor, id);
        Base base = snapshot.base();
        if (!base.manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        Doc file = snapshot.doc(docId);
        var scope = edit == null ? "reindex/" + id + "/" + docId : "chunk/" + id + "/" + docId + "/" + edit;
        var receipt = store.prior(actor, scope, key, input);
        if (receipt != null) return receipt;
        if (KnowledgeProcessing.running(file.index())) throw fail(409, "KNOWLEDGE_INDEX_BUSY");
        boolean enhanced = base.profile().path("enabled").asBoolean();
        boolean forced = input.path("resplit").asBoolean();
        ObjectNode data = file.data().deepCopy();
        data.remove("_index");
        if (input.has("processing")) {
            if (!forced || edit != null) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            if (!file.revision().equals(input.path("revision").asText())
                    || !base.profile().path("revision").asText("0").equals(input.path("profileRevision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            processing.validateFile(actor, base, input.path("processing"));
            data.set("processing", input.get("processing"));
            data.put("processingOwner", actor.userId()).put("profileRevision", input.path("profileRevision").asText());
            data.remove("chunkMode");
        }
        if (forced) {
            data.put("chunkSet", id());
            data.remove(List.of("manual", "annotationId", "annotationBytes"));
        }
        var desired = KnowledgePolicy.chunking(base.profile(), data);
        if (edit == null && !forced && enhanced && (file.image() || data.path("manual").asBoolean()
                || sameBoundaries(desired, data.path("parsedWith"))))
            return processing.reindex(actor, id, docId, key, input);
        if (file.image() && (edit == null && !forced || input.has("text"))) throw fail(422, "KNOWLEDGE_MULTIMODAL_REQUIRED");
        List<Chunk> edited = null;
        if (edit != null || !forced && data.path("manual").asBoolean()) {
            edited = new ArrayList<>();
            for (var entry : processing.artifacts.entries(base, file).path("entries"))
                edited.add(JSON.treeToValue(entry.path("chunk"), Chunk.class));
            if (edit != null) {
                if (!file.revision().equals(input.path("revision").asText())
                        || !KnowledgeProcessing.chunkRevision(base, file).equals(input.path("chunkRevision").asText()))
                    throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                if (edit < 0 || edit >= edited.size()) throw fail(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND");
                var old = edited.get(edit);
                var changes = processing.artifacts.overrides(file);
                String index = Integer.toString(edit);
                if (input.has("text")) {
                    edited.set(edit, new Chunk(edit, old.page(), old.startLine(), old.endLine(), old.heading(),
                            required(input, "text", old.table() ? KnowledgeProtocol.MAX_EXTRACTED_CHARS : KnowledgeProtocol.MAX_CHUNK_CHARS), old.table()));
                    changes.remove(index);
                } else {
                    var note = changes.withObject("/" + index);
                    if (input.has("summary")) {
                        String summary = input.get("summary").asText().strip();
                        if (summary.length() > 160) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
                        note.put("summary", summary);
                    } else {
                        var pairs = note.putArray("faq");
                        for (var pair : input.path("faq")) {
                            var saved = pairs.addObject().put("question", required(pair, "question", 100))
                                    .put("answer", required(pair, "answer", 240));
                            if (pair.has("evidence")) {
                                String quote = required(pair, "evidence", 240);
                                if (!old.text().contains(quote)) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
                                saved.put("evidence", quote);
                            }
                        }
                    }
                }
                processing.artifacts.saveOverrides(data, changes);
                data.put("manual", true);
            }
        }
        if (!file.image() || forced) {
            var parsed = parse(actor, base, data, edited == null ? files.original(file) : null, edited);
            var bytes = KnowledgeFiles.encode(parsed.chunks());
            parsed.describe(data, bytes);
            data.put("indexObjectId", id());
            files.write(data, "index", bytes);
        }
        var job = new KnowledgeProcessing.Job[1];
        var result = store.replace(actor, base, file, scope, key, input, data, edit != null, job);
        processing.submit(job[0]);
        return result;
    }

    static boolean sameBoundaries(JsonNode wanted, JsonNode old) {
        for (String field : List.of("headingLevel", "tableMode", "rowsPerChunk", "minSize", "cleanWhitespace",
                "parentSize", "parentSeparator", "semanticThreshold"))
            if (!wanted.path(field).equals(old.path(field))) return false;
        return wanted.path("mode").asText("auto").equals(old.path("mode").asText("auto"))
                && wanted.path("size").asInt(800) == old.path("size").asInt(800)
                && wanted.path("overlap").asInt() == old.path("overlap").asInt()
                && wanted.path("separator").asText("").equals(old.path("separator").asText(""));
    }
}
