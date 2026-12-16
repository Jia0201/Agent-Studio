package io.agentstudio.mcp.identity;

import io.agentstudio.mcp.protocol.McpFailure;

/** Management tests are owned by a person and a resource revision, never by a pretend Agent. */
public record ResourceTestScope(
        String tenantId,
        String workspaceId,
        String actorId,
        String resourceId,
        String revision,
        String purpose) {
    public ResourceTestScope {
        for (String id : new String[] {tenantId, workspaceId, actorId, resourceId})
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}"))
                throw new McpFailure("INVALID_SCOPE");
        if (revision == null
                || !revision.matches("[1-9][0-9]{0,18}")
                || !"management-test".equals(purpose)) throw new McpFailure("INVALID_SCOPE");
    }
}
