package io.agentstudio.eval.http;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.engine.EvalMetrics;
import io.agentstudio.eval.engine.ExperimentEngine;
import io.agentstudio.eval.engine.GraderEngine;
import io.agentstudio.eval.engine.SkillEvalEngine;
import io.agentstudio.eval.engine.SuiteImporter;
import io.agentstudio.eval.engine.TelemetryEmitter;
import io.agentstudio.eval.engine.TemplateCatalog;
import io.agentstudio.eval.persistence.EvalRepository;
import io.agentstudio.eval.persistence.EvalScope;
import io.agentstudio.eval.persistence.entity.EvalHumanReviewEntity;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Defensive HTTP Router for studio-eval-java covering:
 * - Health & Readiness (/healthz, /readyz)
 * - Agent Evals (/v1/graders, /v1/templates, /v1/suites, /v1/datasets/from-traces, /v1/experiments, /v1/reviews)
 * - Skills Evals (/v1/skills/audit, /v1/skills/suites, /v1/skills/runs)
 * - Legacy Studio Test Compat (/api/agent-applications/{id}/test-suites, /api/agent-test-suites, /api/agent-test-batches)
 *
 * Security guarantees:
 * - Enforces EvalAccessGuard (SHA-256 Bearer or strict loopback without spoofed Forwarded headers)
 * - Enforces max request size cap (413 Payload Too Large)
 * - Adds Cache-Control: private, no-store & X-Content-Type-Options: nosniff on every response
 * - Never logs request bodies, headers, credentials, or stack traces in HTTP error payloads
 */
public class EvalHttpHandler implements HttpHandler {
    private static final Logger LOG = LoggerFactory.getLogger(EvalHttpHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final EvalProperties properties;
    private final EvalAccessGuard accessGuard;
    private final EvalRepository repository;
    private final GraderEngine graderEngine;
    private final ExperimentEngine experimentEngine;
    private final SkillEvalEngine skillEvalEngine;
    private final TemplateCatalog templateCatalog;
    private final TelemetryEmitter telemetryEmitter;

    public EvalHttpHandler(
            EvalProperties properties,
            EvalAccessGuard accessGuard,
            EvalRepository repository,
            GraderEngine graderEngine,
            ExperimentEngine experimentEngine,
            SkillEvalEngine skillEvalEngine,
            TemplateCatalog templateCatalog,
            TelemetryEmitter telemetryEmitter) {
        this.properties = properties;
        this.accessGuard = accessGuard;
        this.repository = repository;
        this.graderEngine = graderEngine;
        this.experimentEngine = experimentEngine;
        this.skillEvalEngine = skillEvalEngine;
        this.templateCatalog = templateCatalog;
        this.telemetryEmitter = telemetryEmitter;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        applyBaseHeaders(exchange);
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = normalizePath(exchange.getRequestURI().getPath());

        if ("OPTIONS".equals(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        if (!accessGuard.isAuthorized(exchange)) {
            sendError(exchange, 401, "Unauthorized");
            return;
        }

        try {
            route(exchange, method, path);
        } catch (EvalApiException apiEx) {
            sendError(exchange, apiEx.status(), SecretScrubber.scrubText(apiEx.getMessage()));
        } catch (IllegalArgumentException badArg) {
            sendError(exchange, 400, "Invalid request parameter");
        } catch (Exception unexpected) {
            // Never log exception messages or stack traces that might echo SQL/URLs/inputs
            LOG.error("eval_http_internal_error type={}", unexpected.getClass().getSimpleName());
            sendError(exchange, 500, "Internal evaluation service error");
        }
    }

    private void route(HttpExchange exchange, String method, String path) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());

        // --- Health & Readiness ---
        if ("GET".equals(method) && "/healthz".equals(path)) {
            ObjectNode out = JSON.createObjectNode();
            out.put("status", "ok");
            out.put("service", "studio-eval-java");
            if (!properties.production()) out.put("engine", "spring-boot+mybatis-plus");
            sendJson(exchange, 200, out);
            return;
        }
        if ("GET".equals(method) && "/readyz".equals(path)) {
            boolean ok = repository.ping();
            ObjectNode out = JSON.createObjectNode();
            out.put("status", ok ? "ready" : "not_ready");
            out.put("db", ok ? "ok" : "unavailable");
            sendJson(exchange, ok ? 200 : 503, out);
            return;
        }

        EvalScope scope = extractScope(exchange);
        List<String> runtimeSecrets = runtimeSecrets();

        // --- Graders & Templates ---
        if ("GET".equals(method) && "/v1/graders".equals(path)) {
            sendItems(exchange, 200, graderEngine.catalogGraders());
            return;
        }
        if ("GET".equals(method) && "/v1/templates".equals(path)) {
            sendItems(exchange, 200, templateCatalog.listTemplates());
            return;
        }
        if ("POST".equals(method) && path.startsWith("/v1/templates/") && path.endsWith("/instantiate")) {
            String templateId = path.substring("/v1/templates/".length(), path.length() - "/instantiate".length());
            ObjectNode out =
                    templateCatalog.instantiate(
                            scope, templateId, query.get("application_id"), repository, runtimeSecrets);
            sendJson(exchange, 201, out);
            return;
        }

        // --- Agent Eval Suites ---
        if ("GET".equals(method) && "/v1/suites".equals(path)) {
            sendItems(exchange, 200, repository.listSuites(scope, query.get("application_id")));
            return;
        }
        if ("POST".equals(method) && "/v1/suites".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            String idemp = header(exchange, "Idempotency-Key");
            sendJson(exchange, 201, repository.createSuite(scope, body, idemp, runtimeSecrets));
            return;
        }
        if ("POST".equals(method) && "/v1/suites/import".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            ObjectNode parsed =
                    SuiteImporter.parseImport(
                            body.path("application_id").asText("default"),
                            body.path("format").asText("studio_json"),
                            body.path("content").asText(""),
                            body.path("suite_name").asText(""));
            sendJson(exchange, 201, repository.createSuite(scope, parsed, null, runtimeSecrets));
            return;
        }
        if (path.startsWith("/v1/suites/")) {
            String rest = path.substring("/v1/suites/".length());
            if ("GET".equals(method) && rest.endsWith("/versions")) {
                String suiteId = rest.substring(0, rest.length() - "/versions".length());
                sendItems(exchange, 200, repository.listSuiteVersions(scope, suiteId));
                return;
            }
            if ("GET".equals(method) && rest.endsWith("/export")) {
                String suiteId = rest.substring(0, rest.length() - "/export".length());
                ObjectNode suite = repository.getSuite(scope, suiteId);
                if (suite == null) throw new EvalApiException(404, "Evaluation suite not found");
                String fmt = query.getOrDefault("format", "promptfoo_yaml");
                if ("promptfoo_yaml".equalsIgnoreCase(fmt)) {
                    sendText(exchange, 200, "text/yaml; charset=utf-8", SuiteImporter.exportPromptfooYaml(suite));
                } else {
                    sendJson(exchange, 200, suite);
                }
                return;
            }
            if (!rest.contains("/")) {
                if ("GET".equals(method)) {
                    ObjectNode suite = repository.getSuite(scope, rest);
                    if (suite == null) throw new EvalApiException(404, "Evaluation suite not found");
                    sendJson(exchange, 200, suite);
                    return;
                }
                if ("PATCH".equals(method)) {
                    ObjectNode body = readJsonObject(exchange);
                    Integer expectedRev = parseOptionalInt(header(exchange, "If-Match"));
                    String idemp = header(exchange, "Idempotency-Key");
                    sendJson(exchange, 200, repository.updateSuite(scope, rest, body, expectedRev, idemp, runtimeSecrets));
                    return;
                }
            }
        }

        // --- Trace-to-Dataset Flywheel ---
        if ("POST".equals(method) && "/v1/datasets/from-traces".equals(path)) {
            var keys = exchange.getRequestHeaders().get("Idempotency-Key");
            if (keys != null && (keys.size() != 1 || keys.get(0).isBlank())) {
                throw new EvalApiException(400, "Expected one Idempotency-Key");
            }
            ObjectNode body = readJsonObject(exchange);
            List<String> traceIds = new ArrayList<>();
            for (JsonNode n : body.path("trace_ids")) {
                if (n.isTextual() && !n.asText().isBlank()) traceIds.add(n.asText().trim());
            }
            if (traceIds.isEmpty()) throw new EvalApiException(400, "trace_ids must contain at least one trace ID");
            boolean includeTraj = body.path("include_trajectory").asBoolean(true);
            boolean includeSafety = body.path("include_safety_grader").asBoolean(true);
            List<ObjectNode> minedCases = telemetryEmitter.mineCasesFromTraces(scope, traceIds, includeTraj, includeSafety);

            ObjectNode suitePayload = JSON.createObjectNode();
            suitePayload.put("application_id", body.path("application_id").asText("default"));
            suitePayload.put("name", body.path("suite_name").asText("Trace Regression Suite"));
            suitePayload.put("description", "Mined from " + traceIds.size() + " production observability trace(s).");
            ArrayNode graders = JSON.createArrayNode();
            if (includeTraj) graders.add(graderSpec("Tool Trajectory", "tool_trajectory", 0.8));
            graders.add(graderSpec("Response Match", "response_match", 0.5));
            if (includeSafety) graders.add(graderSpec("Safety Guardrail", "safety_guardrail", 1.0));
            suitePayload.set("default_graders", graders);
            ArrayNode casesArr = JSON.createArrayNode();
            minedCases.forEach(casesArr::add);
            suitePayload.set("cases", casesArr);

            sendJson(exchange, 201, repository.createSuite(
                    scope, suitePayload, header(exchange, "Idempotency-Key"), runtimeSecrets));
            return;
        }

        // --- Agent Experiments ---
        if ("GET".equals(method) && "/v1/experiments".equals(path)) {
            int limit = parseIntOr(query.get("limit"), 50);
            sendItems(exchange, 200, repository.listExperiments(scope, query.get("application_id"), limit));
            return;
        }
        if ("POST".equals(method) && "/v1/experiments".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            sendJson(exchange, 201, experimentEngine.runExperiment(scope, body, runtimeSecrets));
            return;
        }
        if ("POST".equals(method) && "/v1/experiments/judged".equals(path)) {
            // The development loopback exception is never sufficient for platform judgments.
            if (!accessGuard.hasServiceAuthentication()) {
                throw new EvalApiException(401, "Platform service authentication required");
            }
            sendJson(exchange, 201,
                    experimentEngine.runJudgedExperiment(scope, readJsonObject(exchange), runtimeSecrets));
            return;
        }
        if ("GET".equals(method) && path.startsWith("/v1/experiments/")) {
            String expId = path.substring("/v1/experiments/".length());
            ObjectNode exp = repository.getExperiment(scope, expId);
            if (exp == null) throw new EvalApiException(404, "Experiment not found");
            sendJson(exchange, 200, exp);
            return;
        }

        // --- Human Reviews & Calibration ---
        if ("GET".equals(method) && "/v1/reviews".equals(path)) {
            String expId = query.getOrDefault("experiment_id", "");
            if (expId.isBlank()) throw new EvalApiException(400, "experiment_id query parameter is required");
            List<EvalHumanReviewEntity> entities = repository.listHumanReviewEntities(scope, expId);
            ArrayNode items = JSON.createArrayNode();
            for (EvalHumanReviewEntity e : entities) items.add(EvalRepository.reviewToJson(e));
            ObjectNode out = JSON.createObjectNode();
            out.set("items", items);
            out.set("calibration", EvalMetrics.computeHumanAgreement(entities));
            sendJson(exchange, 200, out);
            return;
        }
        if ("POST".equals(method) && "/v1/reviews".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            String expId = body.path("experiment_id").textValue();
            String caseId = body.path("case_id").textValue();
            JsonNode trial = body.path("trial_index");
            JsonNode score = body.path("score");
            if (expId == null || expId.isBlank() || expId.length() > 64
                    || caseId == null || caseId.isBlank() || caseId.length() > 80
                    || (!trial.isMissingNode() && (!trial.isIntegralNumber() || !trial.canConvertToInt()
                            || trial.intValue() < 0))
                    || !body.path("passed").isBoolean()
                    || (!score.isMissingNode() && (!score.isNumber() || !Double.isFinite(score.doubleValue())
                            || score.doubleValue() < 0 || score.doubleValue() > 1))
                    || (body.has("comment") && (!body.path("comment").isTextual()
                            || body.path("comment").textValue().length() > 2000))) {
                throw new EvalApiException(400, "Invalid evaluation review");
            }
            int trialIndex = trial.asInt(0);
            ObjectNode exp = repository.getExperiment(scope, expId);
            if (exp == null) throw new EvalApiException(404, "Experiment not found");
            Boolean modelPassed = findTrialModelPassed(exp, caseId, trialIndex);
            if (modelPassed == null) throw new EvalApiException(400, "Unknown candidate trial");
            ObjectNode review =
                    repository.addHumanReview(
                            scope,
                            expId,
                            caseId,
                            trialIndex,
                            scope.userId(),
                            body.path("passed").asBoolean(false),
                            body.path("score").asDouble(body.path("passed").asBoolean(false) ? 1.0 : 0.0),
                            body.path("comment").asText(""),
                            modelPassed,
                            runtimeSecrets);
            sendJson(exchange, 201, review);
            return;
        }

        // --- Skills Evaluation ---
        if ("POST".equals(method) && "/v1/skills/audit".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            sendJson(exchange, 200, skillEvalEngine.auditSkill(body));
            return;
        }
        if ("GET".equals(method) && "/v1/skills/suites".equals(path)) {
            sendItems(exchange, 200, repository.listSkillSuites(scope));
            return;
        }
        if ("POST".equals(method) && "/v1/skills/suites".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            sendJson(exchange, 201, repository.createSkillSuite(scope, body, runtimeSecrets));
            return;
        }
        if (path.startsWith("/v1/skills/suites/")) {
            String suiteId = path.substring("/v1/skills/suites/".length());
            if ("GET".equals(method)) {
                ObjectNode s = repository.getSkillSuite(scope, suiteId);
                if (s == null) throw new EvalApiException(404, "Skill evaluation suite not found");
                sendJson(exchange, 200, s);
                return;
            }
            if ("PUT".equals(method) || "PATCH".equals(method)) {
                ObjectNode body = readJsonObject(exchange);
                sendJson(exchange, 200, repository.updateSkillSuite(scope, suiteId, body, runtimeSecrets));
                return;
            }
        }
        if ("GET".equals(method) && "/v1/skills/runs".equals(path)) {
            int limit = parseIntOr(query.get("limit"), 50);
            sendItems(exchange, 200, repository.listSkillRuns(scope, query.get("suite_id"), limit));
            return;
        }
        if ("POST".equals(method) && "/v1/skills/runs".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            sendJson(exchange, 201, skillEvalEngine.executeSkillEvalRun(scope, body, runtimeSecrets));
            return;
        }
        if ("GET".equals(method) && path.startsWith("/v1/skills/runs/")) {
            String runId = path.substring("/v1/skills/runs/".length());
            ObjectNode r = repository.getSkillRun(scope, runId);
            if (r == null) throw new EvalApiException(404, "Skill evaluation run not found");
            sendJson(exchange, 200, r);
            return;
        }

        // --- Legacy Studio Platform Test Compat Routes (camelCase) ---
        if ("GET".equals(method) && path.startsWith("/api/agent-applications/") && path.endsWith("/test-suites")) {
            String appId =
                    path.substring("/api/agent-applications/".length(), path.length() - "/test-suites".length());
            List<ObjectNode> suites = repository.listSuites(scope, appId);
            ArrayNode items = JSON.createArrayNode();
            for (ObjectNode s : suites) items.add(toLegacySuite(s));
            sendJson(exchange, 200, JSON.createObjectNode().set("items", items));
            return;
        }
        if ("POST".equals(method) && "/api/agent-test-suites".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            ObjectNode created =
                    repository.createSuite(
                            scope, fromLegacySuite(body), header(exchange, "Idempotency-Key"), runtimeSecrets);
            sendJson(exchange, 201, toLegacySuite(created));
            return;
        }
        if ("PATCH".equals(method) && path.startsWith("/api/agent-test-suites/")) {
            String suiteId = path.substring("/api/agent-test-suites/".length());
            ObjectNode body = readJsonObject(exchange);
            ObjectNode updated =
                    repository.updateSuite(
                            scope,
                            suiteId,
                            fromLegacySuite(body),
                            parseOptionalInt(header(exchange, "If-Match")),
                            header(exchange, "Idempotency-Key"),
                            runtimeSecrets);
            sendJson(exchange, 200, toLegacySuite(updated));
            return;
        }
        if ("POST".equals(method) && "/api/agent-test-batches".equals(path)) {
            ObjectNode body = readJsonObject(exchange);
            ObjectNode req = JSON.createObjectNode();
            req.put("suite_id", body.path("suiteId").asText(body.path("suite_id").asText("")));
            req.put("candidate_version_id", body.path("candidateVersionId").asText("candidate"));
            if (!body.path("baselineVersionId").asText("").isBlank()) {
                req.put("baseline_version_id", body.path("baselineVersionId").asText());
            }
            req.put("trials", body.path("trials").asInt(1));
            ObjectNode exp = experimentEngine.runExperiment(scope, req, runtimeSecrets);
            sendJson(exchange, 201, toLegacyBatch(exp));
            return;
        }
        if ("GET".equals(method) && path.startsWith("/api/agent-test-batches/")) {
            String batchId = path.substring("/api/agent-test-batches/".length());
            ObjectNode exp = repository.getExperiment(scope, batchId);
            if (exp == null) throw new EvalApiException(404, "Test batch not found");
            sendJson(exchange, 200, toLegacyBatch(exp));
            return;
        }

        sendError(exchange, 404, "Endpoint not found");
    }

    // --- Legacy Conversion Helpers ---

    private static ObjectNode fromLegacySuite(ObjectNode legacy) {
        ObjectNode out = JSON.createObjectNode();
        out.put("application_id", legacy.path("applicationId").asText(legacy.path("application_id").asText("default")));
        out.put("name", legacy.path("name").asText(""));
        out.put("description", legacy.path("description").asText(""));
        out.set("default_graders", legacy.path("defaultGraders").isArray() ? legacy.path("defaultGraders") : JSON.createArrayNode());
        ArrayNode cases = JSON.createArrayNode();
        JsonNode rawCases = legacy.has("cases") ? legacy.get("cases") : JSON.createArrayNode();
        for (JsonNode c : rawCases) {
            if (!c.isObject()) continue;
            ObjectNode item = JSON.createObjectNode();
            item.put("id", c.path("id").asText(""));
            item.put("name", c.path("name").asText(""));
            item.put("input", c.path("input").asText(""));
            item.put("expected_text", c.path("expectedText").asText(c.path("expected_text").asText("")));
            item.set("must_call", c.has("mustCall") ? c.get("mustCall") : c.path("must_call"));
            item.set("must_not_call", c.has("mustNotCall") ? c.get("mustNotCall") : c.path("must_not_call"));
            item.set("expected_trajectory", c.has("expectedTrajectory") ? c.get("expectedTrajectory") : c.path("expected_trajectory"));
            item.put("trajectory_match_mode", c.path("trajectoryMatchMode").asText(c.path("trajectory_match_mode").asText("IN_ORDER")));
            item.set("expected_outcome", c.has("expectedOutcome") ? c.get("expectedOutcome") : c.path("expected_outcome"));
            item.set("rubrics", c.has("rubrics") ? c.get("rubrics") : JSON.createArrayNode());
            cases.add(item);
        }
        out.set("cases", cases);
        return out;
    }

    private static ObjectNode toLegacySuite(ObjectNode s) {
        ObjectNode out = JSON.createObjectNode();
        out.put("id", s.path("id").asText());
        out.put("versionId", s.path("version_id").asText());
        out.put("revision", s.path("revision").asInt(1));
        out.put("applicationId", s.path("application_id").asText());
        out.put("name", s.path("name").asText());
        out.put("description", s.path("description").asText(""));
        out.set("cases", s.path("cases"));
        out.put("createdAt", s.path("created_at").asText());
        out.put("updatedAt", s.path("updated_at").asText());
        return out;
    }

    private static ObjectNode toLegacyBatch(ObjectNode exp) {
        ObjectNode out = JSON.createObjectNode();
        out.put("id", exp.path("id").asText());
        out.put("suiteId", exp.path("suite_id").asText());
        out.put("applicationId", exp.path("application_id").asText());
        out.put("candidateVersionId", exp.path("candidate_version_id").asText());
        if (exp.path("baseline_version_id").isTextual()) {
            out.put("baselineVersionId", exp.path("baseline_version_id").asText());
        }
        out.put("status", exp.path("status").asText("completed"));
        out.put("passRate", exp.path("summary").path("candidate_pass_rate").asDouble(0.0));
        out.put("avgScore", exp.path("summary").path("candidate_avg_score").asDouble(0.0));
        out.set("caseStats", exp.path("case_stats"));
        out.set("comparison", exp.path("comparison"));
        out.put("createdAt", exp.path("created_at").asText());
        return out;
    }

    // --- Transport & Security Helpers ---

    private EvalScope extractScope(HttpExchange exchange) {
        return new EvalScope(
                header(exchange, "X-Studio-Tenant-Id"),
                header(exchange, "X-Studio-Space-Id"),
                header(exchange, "X-Studio-User-Id"));
    }

    private List<String> runtimeSecrets() {
        List<String> list = new ArrayList<>();
        for (String s :
                List.of(
                        properties.judgeApiKey(),
                        properties.platformToken(),
                        properties.observabilityToken(),
                        properties.observationReadSecret(),
                        properties.secret("STUDIO_EVAL_DB_PASSWORD"))) {
            if (s != null && !s.isEmpty()) list.add(s);
        }
        return list;
    }

    private ObjectNode readJsonObject(HttpExchange exchange) throws IOException {
        int maxBytes = properties.maxRequestBytes();
        byte[] bytes;
        try (InputStream in = exchange.getRequestBody();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new EvalApiException(413, "Request payload exceeds allowed size limit");
                }
                out.write(buf, 0, read);
            }
            bytes = out.toByteArray();
        }
        if (bytes.length == 0) {
            return JSON.createObjectNode();
        }
        try {
            JsonNode node = JSON.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw new EvalApiException(400, "JSON request body must be an object");
            }
            return (ObjectNode) node;
        } catch (EvalApiException e) {
            throw e;
        } catch (Exception e) {
            throw new EvalApiException(400, "Malformed JSON request body");
        }
    }

    private void applyBaseHeaders(HttpExchange exchange) {
        Headers resp = exchange.getResponseHeaders();
        resp.set("Cache-Control", "private, no-store");
        resp.set("X-Content-Type-Options", "nosniff");
        String origin = header(exchange, "Origin");
        if (!properties.production() && origin != null && (origin.startsWith("http://127.0.0.1:") || origin.startsWith("http://localhost:"))) {
            resp.set("Access-Control-Allow-Origin", origin);
            resp.set("Vary", "Origin");
            resp.set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
            resp.set("Access-Control-Allow-Headers", "Content-Type, Authorization, Idempotency-Key, If-Match, X-Studio-Tenant-Id, X-Studio-Space-Id, X-Studio-User-Id");
        }
    }

    private void sendItems(HttpExchange exchange, int status, List<ObjectNode> items) throws IOException {
        ArrayNode arr = JSON.createArrayNode();
        items.forEach(arr::add);
        ObjectNode out = JSON.createObjectNode();
        out.set("items", arr);
        sendJson(exchange, status, out);
    }

    private void sendJson(HttpExchange exchange, int status, JsonNode node) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(node);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    private void sendText(HttpExchange exchange, int status, String contentType, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    private void sendError(HttpExchange exchange, int status, String detail) throws IOException {
        ObjectNode err = JSON.createObjectNode();
        err.put("detail", detail == null ? "Request error" : detail);
        sendJson(exchange, status, err);
    }

    private static Boolean findTrialModelPassed(ObjectNode exp, String caseId, int trialIndex) {
        for (JsonNode tr : exp.path("trial_results")) {
            if ("candidate".equals(tr.path("version_label").asText("candidate"))
                    && caseId.equals(tr.path("case_id").asText())
                    && tr.path("trial_index").asInt(-1) == trialIndex) {
                return tr.path("passed").asBoolean();
            }
        }
        return null;
    }

    private static ObjectNode graderSpec(String name, String type, double threshold) {
        ObjectNode g = JSON.createObjectNode();
        g.put("name", name);
        g.put("type", type);
        g.put("threshold", threshold);
        g.put("weight", 1.0);
        return g;
    }

    private static String normalizePath(String raw) {
        if (raw == null || raw.isEmpty()) return "/";
        return raw.length() > 1 && raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    private static String header(HttpExchange exchange, String name) {
        return exchange.getRequestHeaders().getFirst(name);
    }

    private static Integer parseOptionalInt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().replace("\"", "");
        return Integer.parseInt(clean);
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return map;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }
}
