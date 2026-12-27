package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** The authenticated transport owns principal injection and expiration of callback tickets. */
public final class KnowledgeProtocol {
    private KnowledgeProtocol() {}

    /** Source, optional summary and up to two separately searchable questions per chunk. */
    public static final int MAX_VECTOR_LANES = 4;
    public static final int MAX_CHUNK_CHARS = 5000;
    // A logical table is bounded by the existing extracted document budget, not prose length.
    public static final int MAX_EXTRACTED_CHARS = 2048 * 800;
    public static final int FILE_BYTES = 50 * 1024 * 1024;
    public static final int MAX_ENTRIES = 16_384, MAX_TERMS = 500_000, MAX_POSTINGS = 8_000_000;
    public static final int MAX_NORMALIZED_LENGTH = 20_000_000;

    @FunctionalInterface
    public interface Callback {
        JsonNode call(String operation, JsonNode body) throws Exception;
    }

    @FunctionalInterface
    public interface Client<P> extends AutoCloseable {
        JsonNode invoke(String action, P principal, ObjectNode input, Callback callback) throws Exception;
        @Override
        default void close() {}
    }
}
