package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.DelegatedResources;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

public final class PublicationApi {
    public final AgentPublications publications;

    public static PublicationApi connected(ConfigurationStore store, Resources resources, ExecutionLinks execution) {
        return new PublicationApi(store, resources, execution == null ? null : new AgentPublications.Prepare() {
            @Override public JsonNode load(WorkspacePrincipal principal, JsonNode supplied) throws Exception {
                return execution.prepareConfiguration(principal, supplied);
            }
            @Override public JsonNode load(ConfigurationStore.Revision revision) throws Exception {
                return execution.preparePublication(revision);
            }
        });
    }

    public PublicationApi(
            ConfigurationStore store, Resources resources, AgentPublications.Prepare prepare) {
        publications = new AgentPublications(store, resources, prepare);
    }

    public Object decorate(Accounts.Actor actor, Object body) throws Exception {
        if (body == null) return null;
        var value = node(body);
        var summaries = new java.util.ArrayList<com.fasterxml.jackson.databind.node.ObjectNode>();
        if (value.path("application").isObject()
                && value.path("application").has("currentDraftRevision"))
            summaries.add(
                    (com.fasterxml.jackson.databind.node.ObjectNode) value.path("application"));
        for (var item : value.path("items"))
            if (item.isObject() && item.has("currentDraftRevision"))
                summaries.add((com.fasterxml.jackson.databind.node.ObjectNode) item);
        publications.decorateAll(actor, summaries);
        return value;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String[] p = x.getRequestURI().getPath().substring(4).split("/");
        String method = x.getRequestMethod();
        if (p.length == 4 && p[1].equals("agent-applications")) {
            String agent = RequestFields.uuid(p[2]);
            if (p[3].equals("versions")
                    && method.equals("GET")
                    && HttpApi.query(x.getRequestURI().getRawQuery())
                            .equals(java.util.Map.of("view", "summary"))) {
                x.getResponseHeaders().set("Cache-Control", "private, no-store");
                return HttpApi.ok(DelegatedResources.AGENT.summary(publications.db, actor, agent));
            }
            if (p[3].equals("versions") && method.equals("GET"))
                return HttpApi.ok(publications.versions(actor, agent));
            if (p[3].equals("releases") && method.equals("GET"))
                return HttpApi.ok(publications.releases(actor, agent));
            if (p[3].equals("publish") && method.equals("POST"))
                return HttpApi.ok(
                        publications.publish(
                                actor,
                                agent,
                                HttpApi.body(x),
                                x.getRequestHeaders().getFirst("Idempotency-Key")));
        }
        if (p.length == 4
                && p[1].equals("agent-deployments")
                && p[3].equals("rollback")
                && method.equals("POST"))
            return HttpApi.ok(
                    publications.rollback(
                            actor,
                            RequestFields.uuid(p[2]),
                            HttpApi.body(x),
                            x.getRequestHeaders().getFirst("Idempotency-Key")));
        return null;
    }
}
