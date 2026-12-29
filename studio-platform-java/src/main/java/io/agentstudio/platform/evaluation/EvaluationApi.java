package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Authenticated workbench routes only. The normal session and CSRF checks run before dispatch. */
public final class EvaluationApi {
    private static final ContractValidator OFFLINE_TARGET =
            new ContractValidator("evaluation-agent.v1.schema.json", "offline_target");
    private static final ContractValidator OFFLINE_EXPERIMENT =
            new ContractValidator("evaluation-agent.v1.schema.json", "offline_experiment");
    private static final String PREFIX = "/api/eval";
    private static final String ID = "(?!\\.{1,2}(?:/|$))[A-Za-z0-9_.:@-]{1,128}";
    private static final Pattern UPDATE = Pattern.compile("/v1/suites/" + ID);
    private static final Pattern SKILL = Pattern.compile("/v1/skills/suites/" + ID);
    private static final Pattern EXPORT = Pattern.compile("/v1/suites/" + ID + "/export");
    private static final Pattern TEMPLATE = Pattern.compile("/v1/templates/" + ID + "/instantiate");
    private static final Set<String> CREATE = Set.of(
            "/v1/suites", "/v1/suites/import", "/v1/datasets/from-traces", "/v1/experiments",
            "/v1/knowledge/suites", "/v1/reviews", "/v1/skills/suites", "/v1/skills/audit");
    private static final Pattern PART = Pattern.compile("/v1/experiments/part-[a-f0-9-]{36}");
    private static final Pattern JOB = Pattern.compile("/v1/jobs/[a-f0-9-]{36}");
    private static final Pattern APPROVAL = Pattern.compile("/v1/approvals/[A-Za-z0-9_-]{1,64}");
    private static final Set<String> WORKFLOW = Set.of("/v1/generations", "/v1/jobs", "/v1/checks/jobs", "/v1/approvals");
    private final EvaluationClient client;
    private final EvaluationWorkflow workflow;

    public EvaluationApi(PlatformConfiguration config) {
        this(config.evaluation().proxyEnabled() ? EvaluationClient.configured(config) : null);
    }

    public EvaluationApi(PlatformConfiguration config, Resources resources, EvaluationRuntime runtime) {
        this(config.evaluation().proxyEnabled() ? EvaluationClient.configured(config) : null, resources, runtime);
    }

    public EvaluationApi(PlatformConfiguration config, Resources resources, EvaluationRuntime runtime, EvaluationChecks checks) {
        this.client = config.evaluation().proxyEnabled() ? EvaluationClient.configured(config) : null;
        this.workflow = new EvaluationWorkflow(client, resources, runtime, checks);
    }

    EvaluationApi(EvaluationClient client) {
        this(client, null, null);
    }

    EvaluationApi(EvaluationClient client, Resources resources, EvaluationRuntime runtime) {
        this.client = client;
        this.workflow = runtime == null ? null : new EvaluationWorkflow(client, resources, runtime);
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        URI uri = exchange.getRequestURI();
        String method = exchange.getRequestMethod();
        if (!uri.getPath().startsWith(PREFIX + "/")) return null;
        var principal = actor.memberPrincipal();
        URI route = route(method, uri);
        if (client == null) throw fail(503, "EVALUATION_NOT_CONFIGURED");
        String path = route.getPath();
        String key = null;
        String revision = null;
        if (method.equals("PATCH") || method.equals("POST") && (path.equals("/v1/suites") || path.equals("/v1/knowledge/suites"))
                || !method.equals("GET") && exchange.getRequestHeaders().containsKey("Idempotency-Key"))
            key = required(exchange.getRequestHeaders(), "Idempotency-Key", "[A-Za-z0-9_.:-]{1,120}");
        if (method.equals("PATCH")) {
            revision = required(exchange.getRequestHeaders(), "If-Match", "[1-9][0-9]{0,9}");
            if (Long.parseLong(revision) > Integer.MAX_VALUE) throw fail(400, "INVALID_EVAL_REVISION");
        }
        ObjectNode body = null;
        var headers = exchange.getRequestHeaders();
        boolean emptyTemplate = TEMPLATE.matcher(path).matches()
                && !headers.containsKey("Transfer-Encoding")
                && headers.getOrDefault("Content-Length", List.of("0")).equals(List.of("0"));
        if (!method.equals("GET") && !emptyTemplate) {
            body = (ObjectNode) HttpApi.body(exchange, client.maxRequestBytes());
            if (TEMPLATE.matcher(path).matches() && !body.isEmpty())
                throw fail(400, "EVALUATION_BODY_NOT_ALLOWED");
            for (var field : List.of("tenantId", "tenant_id", "spaceId", "space_id", "workspaceId",
                    "workspace_id", "userId", "user_id", "authorization", "credentials", "api_key"))
                if (body.has(field)) throw fail(400, "INVALID_EVALUATION_FIELD");
            if (path.equals("/v1/reviews")) body.put("reviewer", actor.userId());
        } else if (exchange.getRequestBody().read() != -1) {
            throw fail(400, "EVALUATION_BODY_NOT_ALLOWED");
        }
        if (WORKFLOW.contains(path) || JOB.matcher(path).matches() || APPROVAL.matcher(path).matches()) {
            if (workflow == null) throw fail(503, "EVALUATION_NOT_CONFIGURED");
            return workflow.handle(actor, path, key, body);
        }
        // New generated suites include a distinct expansion. Legacy imports may be reviewed in place.
        if (method.equals("POST") && path.equals("/v1/suites") && body.has("evaluation_plan")
                && body.path("cases").size() <= body.at("/evaluation_plan/seeds").size())
            throw fail(422, "EVALUATION_EXPANSION_REQUIRED");
        if (method.equals("POST") && path.equals("/v1/experiments")) {
            for (String target : List.of("candidate_target", "baseline_target")) {
                JsonNode value = body.path(target);
                if (value.isMissingNode()) continue;
                if (!OFFLINE_TARGET.valid(value))
                    throw fail(400, "INVALID_EVALUATION_TARGET");
            }
            if (!OFFLINE_EXPERIMENT.valid(body)) throw fail(400, "INVALID_EVALUATION_FIELD");
        }
        var result = client.forward(method, route, principal, body, key, revision);
        if (result.body() instanceof HttpApi.Binary)
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=promptfoo.yaml");
        return result;
    }

    private static String required(Headers headers, String name, String format) {
        var values = headers.get(name);
        if (values == null || values.size() != 1 || !values.get(0).matches(format))
            throw fail(400, "INVALID_EVALUATION_HEADER");
        return values.get(0);
    }

    static URI route(String method, URI uri) {
        if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null
                || !uri.getRawPath().startsWith(PREFIX + "/v1/")
                || !uri.getRawPath().replace("%40", "@").replace("%3A", ":").equals(uri.getPath()))
            throw fail(400, "INVALID_EVALUATION_ROUTE");
        String path = uri.getPath().substring(PREFIX.length());
        if ("POST".equals(method) && "/v1/skills/runs".equals(path))
            throw fail(410, "EVALUATION_SKILL_SIMULATION_RETIRED");
        String query = uri.getRawQuery();
        if (query != null && (query.isEmpty() || query.length() > 512 || query.contains("&")))
            throw fail(400, "INVALID_EVALUATION_QUERY");
        Map<String, String> fields = HttpApi.query(query);
        boolean valid = switch (method) {
            case "GET" -> switch (path) {
                case "/v1/graders", "/v1/templates", "/v1/knowledge/suites", "/v1/skills/suites" -> fields.isEmpty();
                case "/v1/suites", "/v1/experiments" -> optional(fields, "application_id");
                case "/v1/checks/reports" -> !fields.isEmpty() && optional(fields, "suite_id");
                case "/v1/skills/runs" -> optional(fields, "suite_id");
                case "/v1/reviews" -> !fields.isEmpty() && optional(fields, "experiment_id");
                default -> fields.isEmpty() && (JOB.matcher(path).matches() || APPROVAL.matcher(path).matches() || PART.matcher(path).matches())
                        || EXPORT.matcher(path).matches()
                        && Map.of("format", "promptfoo_yaml").equals(fields);
            };
            case "POST" -> TEMPLATE.matcher(path).matches()
                    ? optional(fields, "application_id")
                    : (CREATE.contains(path) || WORKFLOW.contains(path)) && fields.isEmpty();
            case "PATCH" -> UPDATE.matcher(path).matches() && fields.isEmpty();
            case "PUT" -> SKILL.matcher(path).matches() && fields.isEmpty();
            default -> throw fail(405, "METHOD_NOT_ALLOWED");
        };
        if (!valid) throw fail(400, "INVALID_EVALUATION_ROUTE");
        return URI.create(path + (query == null ? "" : "?" + query));
    }

    private static boolean optional(Map<String, String> fields, String key) {
        return fields.isEmpty() || fields.size() == 1 && fields.getOrDefault(key, "").matches(ID);
    }
}
