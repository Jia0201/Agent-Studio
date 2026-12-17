package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/** Web publication consumption; immutable official sessions remain owned by their login scope. */
public final class PublishedChannelsApi {
    final Resources resources;
    final PublishedExecution execution;

    public PublishedChannelsApi(Resources resources, PublishedExecution execution) {
        this.resources = resources;
        this.execution = execution;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String[] p = x.getRequestURI().getPath().split("/");
        if (p.length != 5 || !p[2].equals("agent-deployments")) return null;
        boolean capabilities = p[4].equals("agent-session-files");
        if (!capabilities && !p[4].equals("runs")) return null;
        if (!x.getRequestMethod().equals(capabilities ? "GET" : "POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        String deployment = RequestFields.uuid(p[3]);
        var pointer =
                resources.db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT agent_id FROM studio_agent_deployment_view WHERE id=?"
                                                + " AND tenant_id=? AND space_id=? AND user_id=?",
                                        deployment,
                                        actor.tenantId(),
                                        actor.spaceId(),
                                        actor.userId()));
        if (pointer == null) throw fail(404, "AGENT_DEPLOYMENT_NOT_FOUND");
        if (capabilities) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return SessionFiles.capabilities(execution.plazaFiles(actor, text(pointer, "agent_id"), deployment));
        }
        var input = HttpApi.body(x, ChannelFiles.MAX_BODY);
        fields(input, "input", "sessionId", "fileAccess", "attachments");
        String key = RequestFields.requestKey(x.getRequestHeaders().getFirst("Idempotency-Key"));
        var accepted = execution.sendPlaza(
                        actor,
                        text(pointer, "agent_id"),
                        input.hasNonNull("sessionId")
                                ? RequestFields.uuid(input.path("sessionId").asText())
                                : null,
                        required(input, "input", 32768),
                        ConfigurationStore.hash("web:" + deployment + ":" + key),
                        deployment,
                        execution.files(input));
        if (accepted.at("/receipt/studio") instanceof ObjectNode studio) studio.put("requestKey", key);
        return new HttpApi.Result(202, accepted);
    }
}
