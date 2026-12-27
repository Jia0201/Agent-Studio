package io.agentstudio.knowledge.elastic;

import java.util.List;
import java.util.Map;

/**
 * Search projection of immutable, authorized document generations. The caller rehydrates hits
 * from the authorized source snapshot. No original text is trusted on the return path.
 */
public interface KnowledgeElastic extends AutoCloseable {
    @Override
    default void close() {}

    record Scope(String tenantId, String baseId, String modelKey, int dimensions) {
        @Override
        public String toString() {
            return "Scope[dimensions=" + dimensions + "]";
        }
    }

    record Item(int chunkIndex, String text, float[] vector) {
        public Item {
            vector = vector == null ? null : vector.clone();
        }

        @Override
        public float[] vector() {
            return vector == null ? null : vector.clone();
        }

        @Override
        public String toString() {
            return "Item[chunkIndex=" + chunkIndex + "]";
        }
    }

    /** BM25 score on the lexical route, raw cosine similarity on the vector route. */
    record Match(String generation, int chunkIndex, double score) {}

    record Results(List<Match> lexical, List<Match> vectors) {
        public Results {
            lexical = List.copyOf(lexical);
            vectors = List.copyOf(vectors);
        }
    }

    boolean configured();

    default com.fasterxml.jackson.databind.JsonNode journal(String tenant, String space, boolean write,
            com.fasterxml.jackson.databind.JsonNode input) throws Exception {
        throw io.agentstudio.knowledge.KnowledgeSupport.fail(503, "KNOWLEDGE_ES_NOT_CONFIGURED");
    }

    /** The generation must be fresh and may only be published after every item is visible. */
    void put(Scope scope, String generation, List<Item> items) throws Exception;

    /** An empty generation allowlist always means no access, never a wildcard. */
    Results search(Scope scope, List<String> generations, String query, float[] vector, int limit)
            throws Exception;

    void remove(Scope scope, String generation) throws Exception;

    default void removeAll(Scope scope, List<String> generations) throws Exception {
        for (String generation : generations) remove(scope, generation);
    }

    /** Only for a deleted library. Never infer this operation from an empty generation list. */
    default void removeBase(String tenantId, String baseId) throws Exception {
        throw new UnsupportedOperationException("Knowledge base removal unavailable");
    }

    static KnowledgeElastic platform(Map<String, String> config) {
        return new ElasticIndex(config, null);
    }
}
