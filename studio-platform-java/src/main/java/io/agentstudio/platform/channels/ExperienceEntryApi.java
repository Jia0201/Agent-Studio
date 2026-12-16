package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

/**
 * Public entry policy only; no private prompts, model configuration, keys or execution evidence.
 */
public final class ExperienceEntryApi {
    final ExperienceApplications experiences;

    public ExperienceEntryApi(ExperienceApplications experiences) {
        this.experiences = experiences;
    }

    public HttpApi.Result handle(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.matches("/api/mobile/experiences/[^/]+/entry")) return null;
        if (!x.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
        var snapshot = experiences.published(RequestFields.uuid(path.split("/")[4]));
        var p = snapshot.publication();
        x.getResponseHeaders().set("Cache-Control", "no-store");
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("experienceId", snapshot.experienceId())
                        .put("accessMode", p.path("accessMode").asText())
                        .put("name", p.at("/presentation/document/name").asText());
        out.set("embedOrigins", p.path("embedOrigins"));
        return HttpApi.ok(out);
    }
}
