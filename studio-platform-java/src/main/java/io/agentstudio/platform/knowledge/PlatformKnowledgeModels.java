package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.models.KnowledgeModelClient;
import io.agentstudio.platform.resources.Resources;

import java.util.ArrayList;
import java.util.List;

/** Keep model gateway details, credential material and vendor responses out of knowledge records. */
final class PlatformKnowledgeModels implements KnowledgeModels {
    private final KnowledgeModelClient client;

    PlatformKnowledgeModels(Resources resources) {
        client = new KnowledgeModelClient(resources);
    }

    @Override
    public List<Option> options(Actor owner) throws Exception {
        return client.options(owner).stream()
                .map(m -> new Option(m.id(), m.version(), m.name(), m.embedding(), m.rerank(),
                        m.multimodal(), m.vision(), m.chat()))
                .toList();
    }

    @Override
    public List<float[]> embed(Actor owner, Ref model, List<Input> inputs, boolean query)
            throws Exception {
        requirePin(model);
        if (inputs == null || inputs.isEmpty() || inputs.size() > 10)
            throw fail(400, "KNOWLEDGE_MODEL_INPUT");
        var texts = new ArrayList<String>(inputs.size());
        String image = "";
        for (Input input : inputs) {
            if (input == null) throw fail(400, "KNOWLEDGE_MODEL_INPUT");
            if (input.imageDataUrl() != null && !input.imageDataUrl().isEmpty()) {
                if (inputs.size() > 1) throw fail(400, "KNOWLEDGE_MODEL_INPUT");
                image = input.imageDataUrl();
            }
            texts.add(input.text() == null ? "" : input.text());
        }
        return client.embed(owner, model.id(), model.version(), texts, image, query);
    }

    @Override
    public double[] rerank(Actor owner, Ref model, String query, List<String> passages)
            throws Exception {
        requirePin(model);
        return client.rerank(owner, model.id(), model.version(), query, passages);
    }

    @Override
    public String describe(Actor owner, Ref model, String imageDataUrl) throws Exception {
        requirePin(model);
        return client.describe(owner, model.id(), model.version(), imageDataUrl);
    }

    @Override
    public String generate(Actor owner, Ref model, String prompt) throws Exception {
        requirePin(model);
        return client.generate(owner, model.id(), model.version(), prompt);
    }

    private static void requirePin(Ref model) {
        if (model == null || model.id() == null || model.id().isBlank() || model.version() <= 0)
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
    }
}
