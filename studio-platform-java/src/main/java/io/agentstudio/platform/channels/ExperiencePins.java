package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory;

import java.sql.Connection;
import java.util.Map;

/** Rebuild the channel projection from fixed IDs; never substitute the latest publication. */
final class ExperiencePins {
    private ExperiencePins() {}

    static ObjectNode home(Map<String, Object> row) throws Exception {
        String body = text(row, "home_json");
        if (!Passwords.digest(body).equals(text(row, "content_hash")))
            throw fail(409, "HOME_PUBLICATION_MISMATCH");
        var result = ExperienceApplications.object().put("revision", text(row, "home_revision"));
        result.set("document", ConfigurationStore.JSON.readTree(body).get("document"));
        return result;
    }

    static ObjectNode publication(Map<String, Object> row, String version, JsonNode home) {
        var pin = ExperienceApplications.object().put("version", version)
                .put("homeId", text(row, "home_id")).put("homeVersionId", text(row, "home_version_id"))
                .put("applicationId", text(row, "agent_id")).put("configurationRevision", text(row, "config_revision"))
                .put("configurationSha256", text(row, "config_hash")).put("releaseId", text(row, "release_id"));
        if (row.get("engine") != null) pin.put("engine", text(row, "engine"));
        var presentation = pin.putObject("presentation").put("homeId", text(row, "home_id"))
                .put("versionId", text(row, "home_version_id")).put("revision", home.get("revision").asText())
                .put("applicationId", text(row, "agent_id")).put("deploymentId", text(row, "deployment_id"));
        presentation.set("document", home.get("document"));
        presentation.putArray("cards");
        return pin;
    }

    static JsonNode bound(Connection c, ExperienceSessionDirectory directory,
            ExperienceConsumers.Consumer consumer, Map<String, Object> row) throws Exception {
        var current = consumer.snapshot().publication().path("presentation");
        var home = text(row, "home_version_id").equals(current.path("versionId").textValue())
                        && text(row, "home_id").equals(current.path("homeId").textValue())
                ? current : home(directory.home(c, consumer.snapshot().owner().principal(), row));
        var result = ExperienceApplications.object().put("bindingId", text(row, "binding_id"));
        if (row.get("session_id") != null) result.put("sessionId", text(row, "session_id"));
        return result.set("publication", publication(row, text(row, "publication_no"), home));
    }
}
