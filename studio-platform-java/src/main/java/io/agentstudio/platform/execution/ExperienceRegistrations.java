package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** Reuse only the gateway's frozen registration. Do not compile, register or grant access here. */
final class ExperienceRegistrations {
    private final Cache<String, RuntimeRegistrar.Prepared> published =
            Caffeine.newBuilder().maximumSize(512).expireAfterWrite(Duration.ofMinutes(15)).build();

    void remember(WorkspacePrincipal owner, JsonNode saved, RuntimeRegistrar.Prepared prepared) throws Exception {
        if (prepared.reference() == null || prepared.epoch() == null) return;
        published.put(RuntimeRegistrar.registrationDigest(owner, saved, false), prepared);
    }

    void forget(WorkspacePrincipal owner, JsonNode saved) throws Exception {
        published.invalidate(RuntimeRegistrar.registrationDigest(owner, saved, false));
    }

    RuntimeRegistrar.Prepared resolve(OfficialServiceClient gateway, WorkspacePrincipal owner,
            JsonNode saved, ApplicationRuntime runtime) throws Exception {
        String digest = RuntimeRegistrar.registrationDigest(owner, saved, false);
        var prepared = published.getIfPresent(digest);
        var scope = gateway.scope(owner);
        if (prepared != null) {
            var receipt = prepared.receipt();
            if (!runtime.engine.equals(receipt.path("engine").textValue())
                    || !scope.path("officialTenant").equals(receipt.path("officialTenant"))
                    || !scope.path("officialNamespace").equals(receipt.path("officialNamespace")))
                throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            return prepared;
        }
        // A platform restart may precede preload. Only look up the exact revision under its owner.
        for (String prefix : List.of("studio-gateway-", "studio-")) {
            String key = prefix + digest;
            String id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
            JsonNode registered;
            try {
                registered = gateway.request(owner, "GET", "/api/v1/agents/" + id + "?registrationOnly=true", null, runtime);
            } catch (ConfigurationStore.Failure missing) {
                if ("OFFICIAL_SERVICE_HTTP_404".equals(missing.getMessage())) continue;
                throw missing;
            }
            var agent = registered.path("agent");
            String ref = registered.path("registrationRef").textValue();
            String epoch = registered.path("registrationEpoch").asText("");
            if (registered.has("definition") || !epoch.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                throw Jdbc.fail(503, "GRANTED_REGISTRATION_UNAVAILABLE");
            if (!id.equals(agent.path("id").textValue()) || !key.equals(agent.path("agentKey").textValue())
                    || !scope.path("officialTenant").equals(agent.path("tenant"))
                    || !scope.path("officialNamespace").equals(agent.path("namespace"))
                    || !runtime.engine.equals(agent.path("engine").textValue())
                    || !runtime.id.equals(agent.path("runtime").textValue())
                    || !"active".equals(agent.path("status").textValue()) || ref == null || ref.isBlank())
                throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            var receipt = ConfigurationStore.JSON.createObjectNode()
                    .put("officialAgentId", id).put("engine", runtime.engine)
                    .put("officialNamespace", agent.get("namespace").asText())
                    .put("officialTenant", agent.get("tenant").asText());
            var found = new RuntimeRegistrar.Prepared(receipt, epoch, ref);
            published.put(digest, found);
            return found;
        }
        throw Jdbc.fail(503, "GRANTED_REGISTRATION_UNAVAILABLE");
    }
}
