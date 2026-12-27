package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.List;

/** Each caller supplies its own authenticated subject and channel-specific session checks. */
final class ChannelFiles {
    static final int MAX_BODY = 4 << 20;

    @FunctionalInterface
    interface SessionAccess {
        void check(String sessionId) throws Exception;
    }

    @FunctionalInterface
    interface CurrentFiles {
        SessionFiles resolve() throws Exception;
    }

    private ChannelFiles() {}

    static ArrayNode input(ExecutionLinks links, JsonNode body) throws Exception {
        if (!body.has("attachments") && !body.has("fileAccess")) return null;
        if (links == null) throw fail(409, "SESSION_FILES_DISABLED");
        return links.files(body);
    }

    static HttpApi.Result handle(
            HttpExchange x,
            String prefix,
            SessionFiles store,
            CurrentFiles current,
            WorkspacePrincipal subject,
            SessionAccess access) throws Exception {
        String path = x.getRequestURI().getPath();
        String root = prefix + "/agent-session-files";
        if (!path.equals(root) && !path.startsWith(root + "/")) return null;
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!x.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (x.getRequestURI().getRawQuery() != null || !path.equals(x.getRequestURI().getRawPath()))
            throw fail(400, "INVALID_SESSION_FILE_PATH");
        // Only new turns depend on today's deployment. Downloads must authorize their own session.
        if (path.equals(root)) return SessionFiles.capabilities(store == null ? null : current.resolve());
        String[] ids = path.substring(root.length() + 1).split("/", -1);
        if (ids.length != 3) throw fail(404, "SESSION_FILE_NOT_FOUND");
        RequestFields.experienceSession(ids[0]);
        for (int i = 1; i < ids.length; ++i)
            if (!ids[i].equals(RequestFields.uuid(ids[i]))) throw fail(400, "INVALID_IDENTIFIER");
        access.check(ids[0]);
        return SessionFiles.download(x, store, subject, ids[0], ids[1], ids[2]);
    }

    static void project(JsonNode run, ObjectNode target) {
        for (String field : List.of("attachments", "generatedFiles")) {
            if (!run.path(field).isArray()) continue;
            var output = target.putArray(field);
            for (var part : run.path(field)) {
                if (!part.isObject()) continue;
                var metadata = output.addObject();
                for (String name : List.of("id", "name", "size", "sha256"))
                    if (part.path(name).isValueNode()) metadata.set(name, part.get(name));
            }
        }
    }
}
