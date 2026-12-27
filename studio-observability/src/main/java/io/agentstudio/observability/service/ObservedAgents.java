package io.agentstudio.observability.service;

import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.security.RequestScope;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Only the current page of root agents leaves the database. */
final class ObservedAgents {
    private ObservedAgents() {}

    static Map<String, Object> page(ObsTraceMapper traces, RequestScope scope, RedactionService redaction,
            String q, int limit, int offset) {
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        var groups = traces.agentPage(scope.tenantId(), scope.workspaceId(), needle, limit, offset);
        // A window count is absent only when a previously populated page has disappeared.
        long total = !groups.isEmpty() ? groups.get(0).total() : offset == 0 ? 0
                : traces.countAgents(scope.tenantId(), scope.workspaceId(), needle);
        var items = groups.stream().map(group -> {
            boolean missing = group.agentId().isEmpty();
            var row = new LinkedHashMap<String, Object>();
            row.put("agent_id", missing ? null : group.agentId());
            row.put("agent_name", missing ? null : redaction.redactString(group.agentName(), false).value());
            row.put("last_seen_ms", group.lastSeen());
            row.put("calls", group.calls());
            row.put("errors", group.errors());
            row.put("llm_calls", group.llms());
            row.put("tool_calls", group.tools());
            return row;
        }).toList();
        return Map.of("items", items, "total", total, "limit", limit, "offset", offset);
    }
}
