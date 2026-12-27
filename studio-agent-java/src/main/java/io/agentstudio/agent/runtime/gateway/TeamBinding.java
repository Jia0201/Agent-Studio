package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import java.util.*;

/** Parsed at registration. Capability lists always come from the compiled root, never model text. */
record TeamBinding(String entryMemberKey, Map<String,RuntimeAgentSpec> members, String mode,
                   int timeoutMs, int steps, boolean peers) {
    static final String FILE = "studio/model-roles.json";
    private static final String TEAM = "studio/fixed-team.json";
    private static final Map<RuntimeAgentSpec,TeamBinding> loaded = Collections.synchronizedMap(new WeakHashMap<>());

    static TeamBinding from(RuntimeAgentSpec spec) {
        if (!spec.definitionFiles().containsKey(FILE)) return null;
        return loaded.computeIfAbsent(spec, TeamBinding::read);
    }

    private static TeamBinding read(RuntimeAgentSpec spec) {
        try {
            var config = JSON.readTree(spec.definitionFiles().get(FILE));
            require(config.isObject() && config.path("version").isInt()
                    && config.get("version").intValue() == 1);
            // Keep the frozen v1 envelope readable. No role reference is resolved or retained.
            if (config.size() == 9) {
                text(config, "decisionType", "llm");
                text(config, "decisionModel", "studio:[a-f0-9]{64}");
                text(config, "orchestrationModel", "studio:[a-f0-9]{64}");
            } else require(config.size() == 6);
            var entry = text(config,"entryMemberKey","[A-Za-z0-9_-]{1,64}");
            var collaboration = text(config,"collaboration","single|supervisor|teams");
            var members = new LinkedHashMap<String,RuntimeAgentSpec>();
            var pins = SessionPermissions.modelPins(spec);
            var raw = spec.definitionFiles().get(TEAM);
            if (raw != null) {
                require(!"single".equals(collaboration));
                JsonNode team = JSON.readTree(raw);
                require("studio-fixed-team/1".equals(team.path("schemaVersion").textValue())
                        && entry.equals(team.path("entryMemberKey").textValue())
                        && team.path("members").isArray() && team.get("members").size() >= 2
                        && team.get("members").size() <= 16);
                var targets = new LinkedHashSet<String>();
                var byKey = new LinkedHashMap<String,JsonNode>();
                for (var m : team.get("members")) {
                    String k = text(m,"key","[A-Za-z][A-Za-z0-9_-]{0,63}");
                    var def = m.path("definition");
                    require(def.isObject() && !def.has(SessionPermissions.MODEL_PINS)
                            && byKey.putIfAbsent(k,def) == null && m.path("allowTargets").isArray());
                    if (entry.equals(k)) {
                        require(spec.modelId().equals(def.path("model").textValue()));
                        for (var target : m.get("allowTargets"))
                            require(target.isTextual() && !entry.equals(target.textValue()) && targets.add(target.textValue()));
                    } else require(m.get("allowTargets").isEmpty());
                }
                require(byKey.containsKey(entry) && !targets.isEmpty());
                for (var key : targets) {
                    var def = byKey.get(key);
                    require(def != null && !def.has("workspaceBinding") && !def.has("workspaceId")
                            && def.path("definitionFiles").isObject() && def.path("system").isTextual()
                            && !def.path("system").asText().isBlank() && def.path("maxIters").isInt());
                    var files = def.get("definitionFiles").fields();
                    while (files.hasNext()) {
                        var f = files.next();
                        require(f.getKey().matches("skills/[A-Za-z][A-Za-z0-9_-]{0,79}/.+")
                                && !f.getKey().contains("..") && f.getValue().isTextual());
                    }
                    // This parsed member is private to the team. Only the root registration
                    // may supply model bindings, never the serialized member file.
                    if (pins != null) ((ObjectNode) def).set(SessionPermissions.MODEL_PINS, pins);
                    var child = MultiRuntimeHttpServer.pinnedSpec(spec.tenant(),spec.namespace(),spec.id(),
                            key,def.path("name").asText(key),def,new LinkedHashMap<>());
                    members.put(key,child);
                }
            } else require(!"teams".equals(collaboration));
            return new TeamBinding(entry, Collections.unmodifiableMap(members), text(config, "mode", "plan|react"),
                    number(config, "timeoutMs", 1000, 300000), number(config, "steps", 1, 16), "teams".equals(collaboration));
        } catch (Exception invalid) {
            throw new IsolatedRuntimeEngine.Unavailable("INVALID_MODEL_ROLES");
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException();
    }
    private static String text(JsonNode v, String k, String pattern) {
        String t = v.path(k).textValue();
        require(t != null && t.matches(pattern));
        return t;
    }
    private static int number(JsonNode v,String k,int min,int max) {
        var n = v.path(k);
        require(n.isInt() && n.intValue() >= min && n.intValue() <= max);
        return n.intValue();
    }
    @Override public String toString() { return "TeamBinding[protected]"; }
}
