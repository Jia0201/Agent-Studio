package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.knowledge.KnowledgeStore.Base;
import io.agentstudio.platform.knowledge.KnowledgeStore.Doc;

/** An unpublished job may write into its own generation only. Readers follow the active head. */
final class KnowledgeArtifacts {
    private final KnowledgeFiles files;

    KnowledgeArtifacts(KnowledgeFiles files) { this.files = files; }

    static ObjectNode location(Base base, JsonNode state) {
        return JSON.createObjectNode().put("baseId", base.id()).put("objectId", state.path("generation").asText());
    }

    private static RuntimeException invalid() { return fail(409, "KNOWLEDGE_INDEX_INVALID"); }

    private static ObjectNode annotationLocation(JsonNode data) {
        return JSON.createObjectNode().put("baseId", data.path("baseId").asText())
                .put("objectId", data.path("annotationId").asText());
    }

    ObjectNode overrides(Doc file) throws Exception {
        var data = file.data();
        if (!data.has("annotationId")) return JSON.createObjectNode();
        var saved = JSON.readTree(files.read(annotationLocation(data), "annotations", data.path("annotationBytes").asInt()));
        if (!(saved instanceof ObjectNode overrides)) throw invalid();
        return overrides;
    }

    void saveOverrides(ObjectNode data, ObjectNode values) throws Exception {
        data.remove(java.util.List.of("annotationId", "annotationBytes"));
        if (values.isEmpty()) return;
        byte[] encoded = JSON.writeValueAsBytes(values);
        data.put("annotationId", io.agentstudio.platform.persistence.Jdbc.id()).put("annotationBytes", encoded.length);
        files.write(annotationLocation(data), "annotations", encoded);
    }

    ObjectNode source(Base base, Doc doc, boolean build) throws Exception {
        var out = JSON.createObjectNode();
        var items = out.putArray("entries");
        var saved = overrides(doc);
        for (var entry : build ? files.entries(doc) : files.entries(base, doc)) {
            ObjectNode item = JSON.valueToTree(entry);
            var value = saved.get(Integer.toString(entry.chunk().index()));
            if (value != null) item.set("enrichment", value);
            items.add(item);
        }
        return out;
    }

    ObjectNode entries(Base base, Doc doc) throws Exception {
        var current = KnowledgeProcessing.active(base, doc);
        if (!current.has("featureBytes"))
            return source(base, doc, false);
        byte[] bytes = files.read(location(base, current), "features", current.path("featureBytes").asInt());
        var features = JSON.readTree(bytes);
        if (!features.isObject() || features.path("entries").size() != current.path("chunkCount").asInt())
            throw invalid();
        return (ObjectNode) features;
    }

    byte[] picture(Base base, Doc doc, int index) throws Exception {
        var state = KnowledgeProcessing.active(base, doc);
        var sizes = state.path("pictureSizes");
        if (!sizes.isArray() || index < 0 || index >= sizes.size()) throw fail(404, "KNOWLEDGE_FILE_NOT_FOUND");
        return files.read(location(base, state), "picture-" + index, sizes.path(index).asInt());
    }

    int writePicture(Base base, ObjectNode state, JsonNode args) throws Exception {
        var sizes = state.withArray("pictureSizes");
        byte[] jpeg = args.path("content").binaryValue();
        int index = sizes.size();
        if (index >= 64 || jpeg == null || jpeg.length < 4 || jpeg.length > 8 * 1024 * 1024
                || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216
                || (jpeg[jpeg.length - 2] & 255) != 255 || (jpeg[jpeg.length - 1] & 255) != 217)
            throw invalid();
        long total = jpeg.length;
        for (var size : sizes) total += size.asInt();
        if (total > 64L * 1024 * 1024) throw fail(413, "KNOWLEDGE_IMAGE_LIMIT");
        files.write(location(base, state), "picture-" + index, jpeg);
        sizes.add(jpeg.length);
        return index;
    }

    void writeFeatures(Base base, Doc doc, ObjectNode state, JsonNode args) throws Exception {
        var entries = args.path("entries");
        if (state.has("featureBytes") || !entries.isArray() || entries.isEmpty() || entries.size() > 2048
                || args.size() != 1)
            throw invalid();
        var manual = overrides(doc);
        int i = 0, failed = 0;
        for (var entry : entries) {
            var chunk = JSON.treeToValue(entry.path("chunk"), KnowledgeFiles.Chunk.class);
            if (chunk == null || chunk.index() != i || !doc.id().equals(entry.path("documentId").asText())
                    || !doc.data().path("name").equals(entry.path("filename"))) throw invalid();
            var meta = entry.path("enrichment");
            if (!meta.isObject() || meta.path("index").asInt(-1) != i++
                    || meta.path("pictures").size() != meta.path("imageCaptions").size()) throw invalid();
            if (meta.has("enrichmentError")) {
                if (!"KNOWLEDGE_MODEL_RESPONSE".equals(meta.path("enrichmentError").asText())) throw invalid();
                failed++;
            }
            if (meta.path("faq").size() > 2 || meta.path("summary").asText("").length() > 160) throw invalid();
            if (meta.has("times") && (!meta.path("times").isArray() || meta.path("times").size() > 8))
                throw invalid();
            for (var time : meta.path("times")) {
                if (!time.isTextual() || time.asText().isBlank() || time.asText().length() > 48) throw invalid();
                boolean present = chunk.text().contains(time.asText());
                for (var caption : meta.path("imageCaptions")) present |= caption.asText().contains(time.asText());
                if (!present) throw invalid();
            }
            for (var pair : meta.path("faq")) {
                String quote = pair.path("evidence").asText("");
                if (quote.isBlank() && manual.path(Integer.toString(chunk.index())).path("faq").equals(meta.path("faq")))
                    continue;
                if (quote.isBlank() || quote.length() > 240 || pair.path("question").asText("").isBlank()
                        || pair.path("answer").asText("").isBlank()) throw invalid();
                boolean present = chunk.text().contains(quote);
                for (var caption : meta.path("imageCaptions")) present |= caption.asText().contains(quote);
                if (!present) throw invalid();
            }
            for (var image : meta.path("pictures"))
                if (!image.isInt() || image.asInt() < 0 || image.asInt() >= state.path("pictureSizes").size())
                    throw invalid();
        }
        if (manual.isEmpty() && failed == entries.size()) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        if (failed > 0) state.put("enrichmentFailures", failed);
        byte[] content = JSON.writeValueAsBytes(args);
        if (content.length > 24 * 1024 * 1024) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
        files.write(location(base, state), "features", content);
        state.put("featureBytes", content.length).put("chunkCount", entries.size());
    }
}
