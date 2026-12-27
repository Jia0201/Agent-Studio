package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;

/** Short-lived, read-only snapshot. The platform supplies only accessible live versions. */
final class KnowledgeStore {
    private KnowledgeStore() {}

    record Base(String id, String tenant, JsonNode profile) {}
    record Doc(String id, String revision, String version, JsonNode data, JsonNode index) {
        boolean image() { return data.path("mimeType").asText().startsWith("image/"); }
    }
    record Snapshot(Base base, List<Doc> files) {
        Snapshot {
            if (base == null || files == null || files.size() > 256)
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            var seen = new HashSet<String>();
            for (var doc : files) if (!seen.add(doc.id())) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            files = List.copyOf(files);
        }

        Doc doc(String id) {
            return files.stream().filter(d -> d.id().equals(id)).findFirst()
                    .orElseThrow(() -> fail(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND"));
        }
    }
}
