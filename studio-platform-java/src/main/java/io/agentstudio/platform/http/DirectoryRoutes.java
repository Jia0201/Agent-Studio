package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.applications.PublicationApi;
import io.agentstudio.platform.channels.MobileExperienceApi;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.resources.DeploymentDirectory;
import io.agentstudio.platform.resources.McpWorkspaceApi;
import io.agentstudio.platform.resources.ResourceEntry;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;
import io.agentstudio.platform.validation.RequestFields;

import java.util.Map;

/** Scope-aware reads perform authorization in the same query as their page data. */
public record DirectoryRoutes(
        Resources resources,
        AgentApplicationsApi agentApplications,
        PublicationApi publications,
        DesignDocumentsApi designDocuments,
        StudioDirectoryApi studioDirectory,
        MobileExperienceApi mobileExperience,
        SkillWorkspaceApi skillWorkspaces,
        McpWorkspaceApi mcpWorkspaces,
        ResourceEntry entry) {
    Result handle(HttpExchange x, String path, String[] p, Map<String, String> query)
            throws Exception {
        String session = HttpApi.cookie(x, "studio_session");
        if (path.equals("/deployments")) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            var scope = WorkspaceScope.session(session);
            return ok(query.isEmpty()
                    ? resources.listDeployments(scope)
                    : DeploymentDirectory.list(resources.db, scope, query));
        }
        if (mobileExperience != null && path.equals("/studio/design-documents")
                && (query.containsKey("scope")
                        || query.getOrDefault("kind", "mobile_home").equals("mobile_home"))) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return mobileExperience.directory(WorkspaceScope.session(session), query);
        }
        String kind =
                switch (path) {
                    case "/agent-resources" -> "agent-resource";
                    case "/studio/design-documents" ->
                            designDocuments == null
                                    ? null
                                    : DesignDocumentsApi.KINDS.get(
                                            query.getOrDefault("kind", "mobile_home"));
                    default -> null;
                };
        if (kind != null) {
            var items = resources.privateLists(WorkspaceScope.session(session), kind).get(kind);
            if (path.equals("/studio/design-documents"))
                return ok(Map.of("items", items.stream().map(designDocuments::record).toList()));
            return ok(path.equals("/agent-resources") ? Map.of("items", items) : items);
        }
        if (agentApplications != null && path.equals("/agent-applications"))
            return ok(
                    agentApplications.list(
                            WorkspaceScope.session(session), query, publications != null));
        if (path.equals("/agent-model-options"))
            return ok(resources.modelOptions(WorkspaceScope.session(session)));
        if (path.equals("/studio/overview")
                && studioDirectory != null
                && "totals".equals(query.get("section")))
            return ok(studioDirectory.homeTotals(WorkspaceScope.session(session)));
        if (path.equals("/studio/resource-entry") && entry != null) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return ok(entry.read(WorkspaceScope.session(session)));
        }
        if (mobileExperience != null
                && p.length == 5
                && p[1].equals("studio")
                && p[2].equals("mobile-homes")
                && p[4].equals("versions")) {

            return ok(
                    Map.of(
                            "items",
                            mobileExperience.homes.directory(
                                    WorkspaceScope.session(session),
                                    RequestFields.uuid(p[3]),
                                    true)));
        }
        if (mobileExperience != null
                && p.length == 4
                && p[1].equals("studio")
                && p[2].equals("mobile-homes")
                && !p[3].equals("initialize")) {

            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            var items =
                    mobileExperience.homes.directory(
                            WorkspaceScope.session(session), RequestFields.uuid(p[3]));
            if (items.isEmpty()) throw fail(404, "RESOURCE_NOT_FOUND");
            return ok(items.get(0));
        }
        if (skillWorkspaces != null && path.equals("/skill-workspaces"))
            return skillWorkspaces.directory(x, WorkspaceScope.session(session));
        if (mcpWorkspaces != null && path.equals("/studio/mcp-workspaces"))
            return mcpWorkspaces.directory(x, WorkspaceScope.session(session));

        return null;
    }

    Result handleAuthenticated(HttpExchange x, Accounts.Actor actor) throws Exception {
        if (studioDirectory != null) {
            var result = studioDirectory.handle(x, actor);
            if (result != null) return result;
        }
        if (designDocuments != null) {
            var result = designDocuments.handle(x, actor);
            if (result != null) return result;
        }
        if (mobileExperience != null) {
            var result = mobileExperience.handle(x, actor);
            if (result != null) return result;
        }
        if (publications != null) {
            var result = publications.handle(x, actor);
            if (result != null) return result;
        }
        if (agentApplications == null) return null;
        var result = agentApplications.handle(x, actor);
        if (result == null || publications == null) return result;
        return new Result(result.status(), publications.decorate(actor, result.body()));
    }
}
