package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.execution.WorkbenchDispatch;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

/** Web publication consumption; immutable official sessions remain owned by their login scope. */
public final class PublishedChannelsApi {
    final PublishedExecution execution;

    public PublishedChannelsApi(PublishedExecution execution) {
        this.execution = execution;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String[] p = x.getRequestURI().getPath().split("/");
        if (p.length != 5 || !p[2].equals("agent-deployments")) return null;
        boolean capabilities = p[4].equals("agent-session-files");
        if (!capabilities && !p[4].equals("runs")) return null;
        if (!x.getRequestMethod().equals(capabilities ? "GET" : "POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (!capabilities) JdbcTiming.mark(TurnPhase.AUTH);
        String deployment = RequestFields.uuid(p[3]);
        if (capabilities) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return SessionFiles.capabilities(execution.plazaFiles(actor, deployment));
        }
        var input = HttpApi.body(x, ChannelFiles.MAX_BODY);
        fields(input, "input", "sessionId", "fileAccess", "attachments");
        String key = RequestFields.requestKey(x.getRequestHeaders().getFirst("Idempotency-Key"));
        String preference = x.getRequestHeaders().getFirst("Prefer");
        boolean deferred = WorkbenchDispatch.PREFERENCE.equalsIgnoreCase(preference);
        boolean async = deferred || "respond-async".equalsIgnoreCase(preference);
        var accepted = execution.sendPlaza(
                        actor,
                        input.hasNonNull("sessionId")
                                ? RequestFields.uuid(input.path("sessionId").asText())
                                : null,
                        required(input, "input", 32768),
                        ConfigurationStore.hash("web:" + deployment + ":" + key),
                        deployment,
                        execution.files(input), async, deferred ? key : null);
        if (async) x.getResponseHeaders().set("Preference-Applied", accepted.has("state") ? WorkbenchDispatch.PREFERENCE : "respond-async");
        if (accepted.at("/receipt/studio") instanceof ObjectNode studio) studio.put("requestKey", key);
        JdbcTiming.reportTurnTiming(x);
        return new HttpApi.Result(202, accepted);
    }
}
