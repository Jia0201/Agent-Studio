package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;

/** Snapshot-local ranking policy. Older libraries have no retrieval object. */
record RetrievalSettings(int recallDepth, double semanticWeight, double bm25Min, double vectorMin,
        int rerankDepth, double rerankMin, int topK, int rrfK) {
    static RetrievalSettings read(JsonNode profile) {
        var settings = profile.path("retrieval");
        if (!settings.isMissingNode() && !settings.isObject()) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        return new RetrievalSettings(
                integer(settings, "recallDepth", 20, 5, 100),
                number(settings, "semanticWeight", 0.75, 0, 1),
                number(settings, "bm25Min", 0, 0, 1),
                number(settings, "vectorMin", -1, -1, 1),
                integer(settings, "rerankDepth", 24, 1, 100),
                number(settings, "rerankMin", 0, 0, 1),
                integer(settings, "topK", 5, 1, 20),
                integer(settings, "rrfK", 60, 1, 200));
    }

    private static int integer(JsonNode settings, String name, int fallback, int min, int max) {
        if (settings.has(name) && !settings.path(name).isIntegralNumber())
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        return (int) number(settings, name, fallback, min, max);
    }

    private static double number(JsonNode settings, String name, double fallback, double min, double max) {
        var field = settings.get(name);
        if (field == null) return fallback;
        double value = field.doubleValue();
        if (!field.isNumber() || !Double.isFinite(value) || value < min || value > max)
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        return value;
    }
}
