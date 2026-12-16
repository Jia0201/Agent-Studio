package io.agentstudio.platform.context;

import java.util.List;

/** The tenant, workspace and subject of a request, independent of its transport. */
public record WorkspacePrincipal(String tenantId, String workspaceId, String userId) {
    public WorkspacePrincipal {
        for (String id : List.of(tenantId, workspaceId, userId))
            if (!id.matches("[A-Za-z0-9_-]{1,64}"))
                throw new IllegalArgumentException("Invalid identity");
    }
}
