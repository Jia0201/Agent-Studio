package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Owns test plans and dispatch receipts only. All execution outcomes are read from official events.
 */
public final class AgentTestingApi implements AutoCloseable {
    static final String SUITE = "agent-test-suite",
            BATCH = "agent-test-batch",
            DELIVERY = "agent-test-delivery";
    final Resources resources;
    final ConfigurationStore store;
    final ExecutionLinks execution;
    final ContractValidator suites = new ContractValidator("legacy-agent-test-suite.schema.json"),
            batches = new ContractValidator("legacy-agent-test-batch.schema.json");
    final ThreadPoolExecutor dispatch, observations;
    final Set<String> active = ConcurrentHashMap.newKeySet();
    final String instance = UUID.randomUUID().toString();

    record Scope(String tenant, String space, String user, String batch) {}

    static final class Snapshot {
        final CompletableFuture<JsonNode> future = new CompletableFuture<>();
        long expires;
    }

    final LinkedHashMap<Scope, Snapshot> snapshots = new LinkedHashMap<>(16, .75f, true);
    volatile boolean closed;

    public AgentTestingApi(
            Resources resources, ConfigurationStore store, ExecutionLinks execution) {
        this(resources, store, execution, StudioExecutors.defaults());
    }

    public AgentTestingApi(
            Resources resources, ConfigurationStore store, ExecutionLinks execution, StudioExecutors pools) {
        this.resources = resources;
        this.store = store;
        this.execution = execution;
        dispatch = pools.workers(Lane.TEST_SUBMIT);
        observations = pools.workers(Lane.TEST_READ);
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath().substring(4),
                method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        String[] p = path.split("/");
        if (p.length == 4
                && p[1].equals("agent-applications")
                && p[3].equals("test-suites")
                && method.equals("GET")) return HttpApi.ok(list(a, RequestFields.uuid(p[2])));
        if (path.equals("/agent-test-suites") && method.equals("POST"))
            return new HttpApi.Result(201, save(a, null, null, key, HttpApi.body(x)));
        if (p.length >= 3 && p[1].equals("agent-test-suites")) {
            String id = RequestFields.uuid(p[2]);
            if (p.length == 3 && method.equals("GET"))
                return HttpApi.ok(suiteRecord(resources.get(a, SUITE, id)));
            if (p.length == 3 && method.equals("PATCH"))
                return HttpApi.ok(
                        save(
                                a,
                                id,
                                RequestFields.revision(x.getRequestHeaders().getFirst("If-Match")),
                                key,
                                HttpApi.body(x)));
            if (p.length == 4 && p[3].equals("versions") && method.equals("GET"))
                return HttpApi.ok(versions(a, id));
        }
        if (path.equals("/agent-test-batches") && method.equals("POST"))
            return new HttpApi.Result(202, start(a, key, HttpApi.body(x)));
        if (p.length == 3 && p[1].equals("agent-test-batches") && method.equals("GET"))
            return HttpApi.ok(batch(a, RequestFields.uuid(p[2])));
        return null;
    }

    static void key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    interface Mutation {
        JsonNode run(Connection c) throws Exception;
    }

    JsonNode once(Accounts.Actor a, String scope, String key, JsonNode input, Mutation mutate)
            throws Exception {
        key(key);
        String scoped = ConfigurationStore.hash(a.tenantId() + ":" + a.spaceId() + ":" + scope),
                digest = ConfigurationStore.hash(json(input));
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    a.userId(),
                                    scoped,
                                    key);
                    if (old != null) {
                        if (!text(old, "digest").equals(digest))
                            throw fail(409, "IDEMPOTENCY_CONFLICT");
                        return ConfigurationStore.JSON.readTree(text(old, "response_json"));
                    }
                    var result = mutate.run(c);
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                + " (?,?,?,?,?)",
                            a.userId(),
                            scoped,
                            key,
                            digest,
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result)));
                    return result;
                });
    }

    JsonNode validateSuite(JsonNode input) {
        if (!input.isObject()) throw fail(400, "INVALID_TEST_SUITE");
        var suite = (ObjectNode) input.deepCopy();
        if (suite.path("name").isTextual()) suite.put("name", suite.path("name").asText().trim());
        for (var test : suite.path("cases"))
            if (test.isObject() && test.path("name").isTextual())
                ((ObjectNode) test).put("name", test.path("name").asText().trim());
        if (!suites.valid(suite)) throw fail(400, "INVALID_TEST_SUITE");
        Set<String> ids = new HashSet<>();
        for (var test : suite.path("cases")) {
            if (!ids.add(test.path("id").asText())) throw fail(400, "DUPLICATE_TEST_CASE");
            var prohibited = new HashSet<String>();
            for (var tool : test.path("mustNotCall")) prohibited.add(tool.asText());
            for (var tool : test.path("mustCall"))
                if (prohibited.contains(tool.asText()))
                    throw fail(400, "CONFLICTING_TOOL_ASSERTION");
        }
        return suite;
    }

    ObjectNode suiteRecord(JsonNode resource) {
        var record = (ObjectNode) resource.path("suite").deepCopy();
        for (String f : List.of("id", "versionId", "revision")) record.set(f, resource.path(f));
        record.put(
                "createdAt",
                resource.path("updatedAt").asText(resource.path("createdAt").asText()));
        return record;
    }

    JsonNode save(Accounts.Actor a, String id, Long revision, String key, JsonNode input)
            throws Exception {
        var suite = validateSuite(input);
        store.get(a.principal(), suite.path("applicationId").asText(), null);
        if (id != null && (revision == null || revision < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return once(
                a,
                "test-suite:" + Objects.toString(id, "new"),
                key,
                node(Map.of("suite", suite, "revision", revision == null ? 0 : revision)),
                c -> {
                    if (id != null) {
                        var current = resources.get(c, a, SUITE, id, null, true);
                        if (!current.path("applicationId").equals(suite.path("applicationId")))
                            throw fail(404, "TEST_SUITE_NOT_FOUND");
                    }
                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("applicationId", suite.path("applicationId").asText())
                                    .put("name", suite.path("name").asText());
                    body.set("suite", suite);
                    return suiteRecord(resources.save(c, a, SUITE, id, body, revision));
                });
    }

    Object list(Accounts.Actor a, String application) throws Exception {
        store.get(a.principal(), application, null);
        var items = new ArrayList<JsonNode>();
        for (var value : resources.list(a, SUITE))
            if (value.path("applicationId").asText().equals(application))
                items.add(suiteRecord(value));
        return Map.of("items", items);
    }

    Object versions(Accounts.Actor a, String id) throws Exception {
        return resources.db.read(
                c -> {
                    resources.get(c, a, SUITE, id, null, false);
                    var items = new ArrayList<JsonNode>();
                    for (var row :
                            rows(
                                    c,
                                    "SELECT id,revision,body_json,created_at FROM"
                                        + " studio_res_version_view WHERE resource_id=? ORDER BY"
                                        + " revision DESC",
                                    id)) {
                        var value =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        value.put("id", id)
                                .put("versionId", text(row, "id"))
                                .put("revision", number(row, "revision"))
                                .put(
                                        "createdAt",
                                        Instant.ofEpochMilli(number(row, "created_at")).toString());
                        items.add(suiteRecord(value));
                    }
                    return Map.of("items", items);
                });
    }

    JsonNode fixedSuite(Accounts.Actor a, String version) throws Exception {
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT r.id,v.revision FROM studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + " WHERE v.id=? AND r.kind=? AND r.tenant_id=? AND"
                                            + " r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",
                                    version,
                                    SUITE,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId());
                    if (row == null) throw fail(404, "TEST_SUITE_VERSION_NOT_FOUND");
                    return resources.get(
                            c, a, SUITE, text(row, "id"), number(row, "revision"), false);
                });
    }

    JsonNode fixedConfiguration(Accounts.Actor a, String application, String version)
            throws Exception {
        var release =
                resources.db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT configuration_revision,configuration_hash FROM"
                                                + " studio_agent_release_view WHERE"
                                                + " application_version_id=? AND agent_id=? AND"
                                                + " tenant_id=? AND space_id=? AND user_id=?",
                                        version,
                                        application,
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId()));
        if (release == null) throw fail(404, "TEST_APPLICATION_VERSION_NOT_FOUND");
        var saved =
                store.get(a.principal(), application, number(release, "configuration_revision"));
        if (!saved.path("contentSha256").asText().equals(text(release, "configuration_hash")))
            throw fail(409, "CONFIGURATION_VERSION_MISMATCH");
        return saved;
    }

    JsonNode start(Accounts.Actor a, String key, JsonNode input) throws Exception {
        key(key);
        if (!batches.valid(input)) throw fail(400, "INVALID_TEST_BATCH");
        if (closed || execution == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        String scopeKey = ConfigurationStore.hash(a.tenantId() + ":" + a.spaceId() + ":test-batch"),
                digest = ConfigurationStore.hash(json(input));
        JsonNode plan =
                resources.db.read(
                        c -> {
                            var old =
                                    one(
                                            c,
                                            "SELECT digest,response_json FROM"
                                                + " studio_biz_request_view WHERE actor_id=? AND"
                                                + " scope_id=? AND request_key=?",
                                            a.userId(),
                                            scopeKey,
                                            key);
                            if (old == null) return null;
                            if (!text(old, "digest").equals(digest))
                                throw fail(409, "IDEMPOTENCY_CONFLICT");
                            return ConfigurationStore.JSON.readTree(text(old, "response_json"));
                        });
        if (plan == null) {
            var suiteResource = fixedSuite(a, input.path("suiteVersionId").asText());
            var suite = validateSuite(suiteResource.path("suite"));
            String application = suite.path("applicationId").asText();
            var versionIds = new ArrayList<String>();
            versionIds.add(input.path("candidateVersionId").asText());
            if (input.hasNonNull("baselineVersionId"))
                versionIds.add(input.path("baselineVersionId").asText());
            if (new HashSet<>(versionIds).size() != versionIds.size())
                throw fail(400, "TEST_BASELINE_EQUALS_CANDIDATE");
            if (input.path("confirmedRunCount").asInt()
                    != suite.path("cases").size() * versionIds.size())
                throw fail(400, "TEST_COUNT_MISMATCH");
            var body =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("applicationId", application)
                            .put("suiteVersionId", input.path("suiteVersionId").asText())
                            .put("confirmedRunCount", input.path("confirmedRunCount").asInt())
                            .put("name", suite.path("name").asText());
            body.set("suite", suite);
            var pinned = body.putArray("versions");
            // Compile/version checks may contact the MCP adapter; never hold a database transaction
            // here.
            for (String version : versionIds) {
                var fixed = fixedConfiguration(a, application, version);
                execution.validate(a.principal(), fixed);
                pinned.addObject()
                        .put("applicationVersionId", version)
                        .put("configurationRevision", fixed.path("revision").asLong())
                        .put("contentSha256", fixed.path("contentSha256").asText());
            }
            plan =
                    once(
                            a,
                            "test-batch",
                            key,
                            input,
                            c -> resources.save(c, a, BATCH, null, body, null));
        }
        final JsonNode fixedPlan = plan;
        String id = plan.path("id").asText();
        if (active.add(id))
            try {
                dispatch.execute(
                        () -> {
                            try {
                                submitPending(a, fixedPlan);
                            } finally {
                                active.remove(id);
                                invalidate(a, id);
                            }
                        });
            } catch (RejectedExecutionException unavailable) {
                active.remove(id);
                throw fail(503, "TEST_SUBMISSION_QUEUE_FULL");
            }
        return batch(a, id);
    }

    ObjectNode plannedView(JsonNode plan) {
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", plan.path("id").asText())
                        .put("suiteVersionId", plan.path("suiteVersionId").asText())
                        .put("name", plan.path("name").asText());
        var items = result.putArray("items");
        for (var version : plan.path("versions"))
            for (var test : plan.at("/suite/cases"))
                items.add(baseItem(test, version).put("status", "not_submitted"));
        return result;
    }

    static ObjectNode baseItem(JsonNode test, JsonNode version) {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("caseId", test.path("id").asText())
                        .put("name", test.path("name").asText())
                        .put("applicationVersionId", version.path("applicationVersionId").asText());
        out.putArray("failures");
        return out;
    }

    JsonNode delivery(Connection c, Accounts.Actor a, String batch, int index) throws Exception {
        var row =
                one(
                        c,
                        "SELECT r.id FROM studio_res_item_view r JOIN studio_res_version_view v ON"
                            + " v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=?"
                            + " AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE"
                            + " AND JSON_VALUE(v.body_json,'$.batchId')=? AND"
                            + " JSON_VALUE(v.body_json,'$.index')=?",
                        a.tenantId(),
                        a.spaceId(),
                        a.userId(),
                        DELIVERY,
                        batch,
                        Integer.toString(index));
        return row == null ? null : resources.get(c, a, DELIVERY, text(row, "id"), null, false);
    }

    void submitPending(Accounts.Actor a, JsonNode plan) {
        String batch = plan.path("id").asText();
        int index = 0;
        for (var version : plan.path("versions"))
            for (var test : plan.at("/suite/cases")) {
                final int position = index++;
                if (closed || Thread.currentThread().isInterrupted()) return;
                JsonNode claim = null;
                try {
                    String
                            sessionKey =
                                    ConfigurationStore.hash("agent-test:" + batch + ":" + position),
                            sessionId =
                                    UUID.nameUUIDFromBytes(
                                                    (a.tenantId()
                                                                    + "/"
                                                                    + a.spaceId()
                                                                    + "/"
                                                                    + a.userId()
                                                                    + "/"
                                                                    + sessionKey)
                                                            .getBytes(StandardCharsets.UTF_8))
                                            .toString();
                    claim =
                            resources.db.tx(
                                    c -> {
                                        resources.writeContext(c, a);
                                        resources.get(c, a, BATCH, batch, null, false);
                                        if (delivery(c, a, batch, position) != null) return null;
                                        var body =
                                                ConfigurationStore.JSON
                                                        .createObjectNode()
                                                        .put("batchId", batch)
                                                        .put("index", position)
                                                        .put("phase", "claimed")
                                                        .put("dispatcherId", instance)
                                                        .put("sessionId", sessionId)
                                                        .put("sessionKey", sessionKey)
                                                        .put("claimedAt", Instant.now().toString());
                                        return resources.save(c, a, DELIVERY, null, body, null);
                                    });
                    if (claim == null) continue;
                    invalidate(a, batch);
                    var fixed =
                            store.get(
                                    a.principal(),
                                    plan.path("applicationId").asText(),
                                    version.path("configurationRevision").asLong());
                    if (!fixed.path("contentSha256").equals(version.path("contentSha256")))
                        throw fail(409, "CONFIGURATION_VERSION_MISMATCH");
                    execution.createSession(
                            a.principal(),
                            plan.path("applicationId").asText(),
                            version.path("configurationRevision").asLong(),
                            sessionKey);
                    var receipt =
                            execution.send(
                                    a.principal(),
                                    sessionId,
                                    sessionKey,
                                    test.path("input").asText());
                    finish(
                            a,
                            claim,
                            "acknowledged",
                            receipt.at("/studio/beforeSequence").asLong(-1),
                            null);
                } catch (Exception problem) {
                    if (claim != null)
                        try {
                            finish(a, claim, "unknown", -1, "TEST_DISPATCH_RESULT_UNKNOWN");
                        } catch (Exception persistenceUnknown) {
                            /* The durable claim is intentionally never replayed. */
                        }
                    if (Thread.currentThread().isInterrupted() || closed) return;
                } finally {
                    invalidate(a, batch);
                }
            }
    }

    void finish(Accounts.Actor a, JsonNode claim, String phase, long before, String code)
            throws Exception {
        resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var current =
                            resources.get(c, a, DELIVERY, claim.path("id").asText(), null, true);
                    if (!current.path("phase").asText().equals("claimed")) return null;
                    var body = (ObjectNode) current.deepCopy();
                    Resources.strip(body);
                    body.put("phase", phase)
                            .put("beforeSequence", before)
                            .put("recordedAt", Instant.now().toString());
                    if (code != null) body.put("errorCode", code);
                    resources.save(
                            c,
                            a,
                            DELIVERY,
                            claim.path("id").asText(),
                            body,
                            current.path("revision").asLong());
                    return null;
                });
    }

    void invalidate(Accounts.Actor a, String id) {
        synchronized (snapshots) {
            var key = new Scope(a.tenantId(), a.spaceId(), a.userId(), id);
            var old = snapshots.get(key);
            if (old != null && old.future.isDone()) snapshots.remove(key);
        }
    }

    JsonNode batch(Accounts.Actor a, String id) throws Exception {
        var plan = resources.get(a, BATCH, id);
        store.get(a.principal(), plan.path("applicationId").asText(), null);
        var scope = new Scope(a.tenantId(), a.spaceId(), a.userId(), id);
        Snapshot value;
        boolean leader = false;
        synchronized (snapshots) {
            value = snapshots.get(scope);
            if (value != null && value.future.isDone() && value.expires <= System.nanoTime()) {
                snapshots.remove(scope);
                value = null;
            }
            if (value == null) {
                if (snapshots.size() >= 128) {
                    var iterator = snapshots.entrySet().iterator();
                    while (iterator.hasNext())
                        if (iterator.next().getValue().future.isDone()) {
                            iterator.remove();
                            break;
                        }
                }
                if (snapshots.size() >= 128) throw fail(503, "TEST_OBSERVATION_BUSY");
                value = new Snapshot();
                snapshots.put(scope, value);
                leader = true;
            }
        }
        if (leader)
            try {
                var result = observe(a, plan);
                value.expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                value.future.complete(result);
            } catch (Exception error) {
                synchronized (snapshots) {
                    snapshots.remove(scope);
                }
                value.future.completeExceptionally(error);
                throw error;
            }
        try {
            return value.future.get(5, TimeUnit.SECONDS).deepCopy();
        } catch (ExecutionException e) {
            throw fail(503, "TEST_OBSERVATION_UNAVAILABLE");
        } catch (TimeoutException e) {
            throw fail(503, "TEST_OBSERVATION_BUSY");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail(503, "TEST_OBSERVATION_INTERRUPTED");
        }
    }

    JsonNode observe(Accounts.Actor a, JsonNode plan) throws Exception {
        var result = plannedView(plan);
        var mappings = new HashMap<Integer, JsonNode>();
        for (var row :
                resources.db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT v.body_json FROM studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + " AND v.revision=r.revision WHERE r.tenant_id=? AND"
                                            + " r.space_id=? AND r.owner_id=? AND r.kind=? AND"
                                            + " r.deleted=FALSE AND"
                                            + " JSON_VALUE(v.body_json,'$.batchId')=?",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        DELIVERY,
                                        plan.path("id").asText()))) {
            var value = ConfigurationStore.JSON.readTree(text(row, "body_json"));
            mappings.put(value.path("index").asInt(), value);
        }
        var fixed = new HashMap<String, JsonNode>();
        for (var version : plan.path("versions"))
            fixed.put(
                    version.path("applicationVersionId").asText(),
                    store.get(
                            a.principal(),
                            plan.path("applicationId").asText(),
                            version.path("configurationRevision").asLong()));
        var futures = new ArrayList<Future<JsonNode>>();
        int index = 0;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (var version : plan.path("versions"))
            for (var test : plan.at("/suite/cases")) {
                var item = (ObjectNode) result.path("items").get(index);
                var mapping = mappings.get(index++);
                if (mapping == null) {
                    futures.add(null);
                    continue;
                }
                item.put("sessionId", mapping.path("sessionId").asText())
                        .put("submissionStatus", mapping.path("phase").asText());
                try {
                    futures.add(
                            observations.submit(
                                    () ->
                                            observeCase(
                                                    a,
                                                    plan,
                                                    test,
                                                    version,
                                                    mapping,
                                                    fixed.get(
                                                            version.path("applicationVersionId")
                                                                    .asText()))));
                } catch (RejectedExecutionException overloaded) {
                    unavailable(item, "读取官方运行记录繁忙，请重试");
                    futures.add(null);
                }
            }
        try {
            for (int i = 0; i < futures.size(); i++) {
                var future = futures.get(i);
                if (future == null) continue;
                try {
                    var item =
                            future.isDone()
                                    ? future.get()
                                    : future.get(
                                            Math.max(1, end - System.nanoTime()),
                                            TimeUnit.NANOSECONDS);
                    ((ArrayNode) result.path("items")).set(i, item);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    unavailable((ObjectNode) result.path("items").get(i), "读取已中断，未采集明确结果");
                } catch (ExecutionException | TimeoutException | CancellationException error) {
                    unavailable((ObjectNode) result.path("items").get(i), "未能读取官方运行证据，不代表测试通过");
                }
            }
        } finally {
            for (var f : futures) if (f != null && !f.isDone()) f.cancel(true);
            observations.purge();
        }
        result.put("observedAt", Instant.now().toString()).put("cacheTtlMs", 5000);
        return result;
    }

    static void unavailable(ObjectNode item, String reason) {
        item.put("status", "observation_unavailable");
        item.putArray("failures").add(reason);
    }

    JsonNode observeCase(
            Accounts.Actor a,
            JsonNode plan,
            JsonNode test,
            JsonNode version,
            JsonNode mapping,
            JsonNode saved)
            throws Exception {
        var out =
                baseItem(test, version)
                        .put("sessionId", mapping.path("sessionId").asText())
                        .put("submissionStatus", mapping.path("phase").asText());
        var failures = (ArrayNode) out.path("failures");
        String phase = mapping.path("phase").asText();
        JsonNode raw;
        try {
            raw = execution.runtimeEvents(a.principal(), mapping.path("sessionId").asText(), "0");
        } catch (Exception missing) {
            if (phase.equals("claimed")
                    && active.contains(plan.path("id").asText())
                    && mapping.path("dispatcherId").asText().equals(instance))
                return out.put("status", "running");
            if (phase.equals("unknown") || phase.equals("claimed")) {
                out.put("status", "unknown");
                failures.add("提交结果未知，未自动重投；请先核对执行服务");
                return out;
            }
            throw missing;
        }
        if (!raw.isArray()) throw fail(502, "OFFICIAL_EVENTS_INVALID");
        var link =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", mapping.path("sessionId").asText());
        var runs = LegacyExecutionProjection.runs(link, saved, raw);
        JsonNode run = null;
        for (var r : runs) {
            if (r.path("startSequence").asLong() > mapping.path("beforeSequence").asLong(-1)) {
                if (run != null) {
                    unavailable(out, "会话内出现多个运行，无法唯一关联本次用例");
                    return out;
                }
                run = r;
            }
        }
        if (run == null) {
            if (phase.equals("acknowledged")
                    || phase.equals("claimed")
                            && active.contains(plan.path("id").asText())
                            && mapping.path("dispatcherId").asText().equals(instance))
                return out.put("status", "running");
            out.put("status", "unknown");
            failures.add("尚未采集本次运行标识，未知提交不会自动重投");
            return out;
        }
        out.put("runId", run.path("id").asText()).put("runStatus", run.path("status").asText());
        String status = run.path("status").asText();
        if (!Set.of("succeeded", "failed", "cancelled", "timed_out", "unknown").contains(status))
            return out.put("status", "running");
        if (!status.equals("succeeded")) {
            failures.add("运行状态：" + status);
            return out.put("status", "failed");
        }
        String expected = test.path("expectedText").asText();
        if (!expected.isEmpty() && !run.at("/result/text").asText("").contains(expected))
            failures.add("输出未包含期望文本");
        var tools = new HashSet<String>();
        boolean missingNames = false;
        for (var event : LegacyExecutionProjection.forRun(raw, run.path("id").asText()))
            if (LegacyExecutionProjection.type(event).equals("agent.tool_use")) {
                var name = event.at("/payload/name");
                if (!name.isTextual() || name.asText().isBlank()) missingNames = true;
                else tools.add(name.asText());
            }
        if (missingNames
                && (!test.path("mustCall").isEmpty() || !test.path("mustNotCall").isEmpty())) {
            unavailable(out, "工具调用名称未完整采集，不能判定工具断言通过");
            return out;
        }
        for (var tool : test.path("mustCall"))
            if (!tools.contains(tool.asText())) failures.add("未调用必需工具：" + tool.asText());
        for (var tool : test.path("mustNotCall"))
            if (tools.contains(tool.asText())) failures.add("调用了禁止工具：" + tool.asText());
        out.putArray("observedToolNames").addAll((ArrayNode) node(new TreeSet<>(tools)));
        return out.put("status", failures.isEmpty() ? "passed" : "failed");
    }

    @Override
    public void close() {
        closed = true;
        StudioExecutors.stop(dispatch, observations);
        active.clear();
        synchronized (snapshots) {
            snapshots.clear();
        }
    }
}
