package io.agentstudio.platform.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

public interface KnowledgeAccess {
    ArrayNode catalog(WorkspacePrincipal principal) throws Exception;

    void require(WorkspacePrincipal principal, JsonNode pins) throws Exception;

    ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query) throws Exception;

    default ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query, String previousQuestion)
            throws Exception {
        return search(principal, pins, query);
    }

    boolean visible(WorkspacePrincipal principal, JsonNode pin, String docId, String docRevision)
            throws Exception;
}
