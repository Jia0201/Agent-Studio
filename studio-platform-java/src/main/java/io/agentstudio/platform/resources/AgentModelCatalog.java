package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.validation.RuntimePolicy;
import java.util.*;

/** Only the deployment identities and compatible runtimes used by agent selectors. */
public class AgentModelCatalog {
    private static final List<String> RUNTIMES = List.of("agentscope", "pi", "google-adk");
    public final ArrayNode models = JSON.createArrayNode();
    // A null protocol is a valid legacy Chat Completions base URL.
    protected final Map<String, String> modelProtocols = new HashMap<>();
    protected final SessionMode sessionMode;

    protected AgentModelCatalog(Map<String, List<JsonNode>> items, SessionMode sessionMode) {
        this.sessionMode = sessionMode;
        var providers = new HashMap<String, JsonNode>();
        var credentials = new HashMap<String, String>();
        for (var p : items.get("provider"))
            if (p.path("enabled").asBoolean(true)) providers.put(p.path("id").asText(), p);
        for (var c : items.get("credential"))
            if (c.path("enabled").asBoolean() && !c.path("revoked").asBoolean())
                credentials.put(c.path("id").asText(), c.path("providerId").asText());
        for (var m : items.get("deployment")) {
            String provider = m.path("providerId").asText();
            if (!m.path("enabled").asBoolean(true)
                    || !providers.containsKey(provider)
                    || !AgentModelEndpoint.supports(providers.get(provider), m.path("config"))
                    || !provider.equals(credentials.get(m.path("credentialId").asText()))) continue;
            for (var op : m.at("/config/capabilities/operations")) {
                if (!op.asText().equals("chat")) continue;
                String model = m.at("/config/model").asText(),
                        name = m.path("name").asText(),
                        id = m.path("id").asText();
                String protocol = AgentModelEndpoint.pinProtocol(providers.get(provider), m.path("config"));
                var item = models.addObject().put("id", id).put("name", name).put("model", model);
                if (m.path("config").has("contextWindow"))
                    item.set("contextWindow", m.at("/config/contextWindow"));
                var runtimes = item.putArray("runtimes");
                for (String runtime : RUNTIMES) {
                    if (RuntimePolicy.supportsProtocol(
                            JSON.createObjectNode().put("runtime", runtime), protocol, sessionMode))
                        runtimes.add(runtime);
                }
                modelProtocols.put(id, protocol);
                break;
            }
        }
    }
}
