package io.agentstudio.platform.knowledge;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;

import java.util.List;

/**
 * Only the verified owner of a pinned deployment can authorize inference. Query and document
 * vectors are aligned with the input list. Images are inline PNG or JPEG, never remote URLs.
 */
public interface KnowledgeModels {
    record Ref(String id, int version) {}

    record Option(
            String id,
            int version,
            String name,
            boolean embedding,
            boolean rerank,
            boolean multimodal,
            boolean vision,
            boolean chat) {
        public Option(String id, int version, String name, boolean embedding, boolean rerank,
                boolean multimodal, boolean vision) {
            this(id, version, name, embedding, rerank, multimodal, vision, vision);
        }
    }

    record Input(String text, String imageDataUrl) {
        @Override
        public String toString() {
            return "Input[redacted]";
        }
    }

    List<Option> options(Accounts.Actor owner) throws Exception;

    List<float[]> embed(Accounts.Actor owner, Ref model, List<Input> inputs, boolean query)
            throws Exception;

    double[] rerank(Accounts.Actor owner, Ref model, String query, List<String> passages)
            throws Exception;

    String describe(Accounts.Actor owner, Ref model, String imageDataUrl) throws Exception;

    default String generate(Accounts.Actor owner, Ref model, String prompt) throws Exception {
        throw io.agentstudio.platform.persistence.Jdbc.fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
    }

    static KnowledgeModels platform(Resources resources) {
        return new PlatformKnowledgeModels(resources);
    }
}
