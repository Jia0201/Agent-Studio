package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Set;

/** Publishes a real workspace package using only the test database and in-memory blob store. */
public final class EvaluationSkillSourceFixture {
    public final SkillRuntimeFiles files;
    public final ObjectNode pin;
    public final String versionId;

    public EvaluationSkillSourceFixture(Resources resources, Accounts.Actor actor) throws Exception {
        var blobs = new SkillPackagesApi.Blobs() {
            final HashMap<String, byte[]> archive = new HashMap<>();
            public void put(String key, byte[] bytes) { archive.put(key, bytes.clone()); }
            public byte[] get(String key) { return archive.get(key); }
        };
        files = new SkillRuntimeFiles(resources, blobs);
        var workspace = new SkillWorkspaceApi(resources, blobs, new SkillWorkspaceChecks(null, Set.of(), true));
        var document = JSON.createObjectNode().put("name", "order_status")
                .put("description", "查询订单状态").put("skillType", "instruction");
        document.putArray("files").add(SkillWorkspaceFiles.file("SKILL.md",
                "# Order status\nRead the status of an order.\n".getBytes(StandardCharsets.UTF_8)));
        var skill = workspace.save(actor, null, document, id()).path("id").asText();
        var draft = workspace.detail(actor, skill);
        var released = workspace.publish(actor, skill, JSON.createObjectNode()
                .put("expectedRevision", draft.path("draftRevision").asText())
                .put("contentDigest", draft.path("contentDigest").asText()), id());
        var snapshot = workspace.history(actor, skill, released.path("version").asLong());
        pin = JSON.createObjectNode().put("skill_id", skill)
                .put("published_version", snapshot.path("version").asText())
                .put("content_digest", snapshot.path("contentDigest").asText());
        var runner = new EvaluationSkillRunner(workspace);
        assertThrows(ConfigurationStore.Failure.class, () -> runner.verifyPublished(actor,
                pin.deepCopy().put("content_digest", "0".repeat(64))));
        versionId = runner.verifyPublished(actor, pin);
    }
}
