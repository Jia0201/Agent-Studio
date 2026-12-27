package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceCredentials;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory.First;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.util.*;

/** Consumer/session bindings only. Execution and events remain official Service authority. */
public final class ExperienceChannelApi {
    static final String KIND = "experience-session";
    final ExperienceConsumers consumers;
    final Resources resources;
    final GrantedExperienceExecution execution;
    private final AgentIconsApi icons;

    public ExperienceChannelApi(
            ExperienceConsumers consumers,
            GrantedExperienceExecution execution) {
        this(consumers, execution, null);
    }

    public ExperienceChannelApi(
            ExperienceConsumers consumers,
            GrantedExperienceExecution execution,
            AgentIconsApi icons) {
        this.icons = icons;
        this.consumers = consumers;
        resources = consumers.resources;
        this.execution = execution;
    }

    public static boolean owns(String path) {
        return path.startsWith("/api/mobile/experience-channel/");
    }

    static GrantedExperienceExecution.Grant grant(ExperienceApplications.Snapshot snapshot) {
        return grant(snapshot, null);
    }

    private static GrantedExperienceExecution.Grant grant(
            ExperienceApplications.Snapshot snapshot, ExperienceConsumers.Consumer consumer) {
        if (consumer != null && (!consumer.snapshot().owner().equals(snapshot.owner())
                || !consumer.snapshot().experienceId().equals(snapshot.experienceId())))
            throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
        var p = snapshot.publication();
        return new GrantedExperienceExecution.Grant(
                snapshot.owner().principal(),
                p.path("applicationId").asText(),
                p.path("configurationRevision").asLong(),
                p.path("configurationSha256").asText(),
                p.path("releaseId").asText(),
                p.path("engine").textValue(),
                consumer == null ? null : consumer.verifiedPreviewConsumer());
    }

    void runtime() {
        if (execution == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
    }

    private static ExperienceSessionDirectory directory(ExperienceConsumers.Consumer consumer) {
        return new ExperienceSessionDirectory(consumer.runtimePrincipal(),
                consumer.snapshot().experienceId(), consumer.identityKind());
    }

    JsonNode binding(ExperienceConsumers.Consumer consumer, String session) throws Exception {
        RequestFields.experienceSession(session);
        var directory = directory(consumer);
        return resources.db.read(c -> {
            var row = directory.find(c, session, false);
            if (row != null) return ExperiencePins.bound(c, directory, consumer, row);
            var legacy = directory.legacy(c, session, false);
            if (legacy == null) throw fail(404, "EXPERIENCE_SESSION_NOT_FOUND");
            return checked(legacy, consumer);
        });
    }

    JsonNode checked(Map<String, Object> row, ExperienceConsumers.Consumer consumer)
            throws Exception {
        String encoded = text(row, "body_json");
        if (!Passwords.digest(encoded).equals(text(row, "content_hash")))
            throw fail(409, "EXPERIENCE_SESSION_HASH_MISMATCH");
        var body = (ObjectNode) ConfigurationStore.JSON.readTree(encoded);
        if (!body.path("consumerId").asText().equals(consumer.id())
                || !body.path("experienceId").asText().equals(consumer.snapshot().experienceId())
                || !body.path("identityKind").asText().equals(consumer.identityKind()))
            throw fail(404, "EXPERIENCE_SESSION_NOT_FOUND");
        body.put("bindingId", text(row, "id"));
        return body;
    }

    ExperienceApplications.Snapshot fixed(ExperienceConsumers.Consumer consumer, JsonNode binding) {
        return new ExperienceApplications.Snapshot(
                consumer.snapshot().owner(),
                consumer.snapshot().experienceId(),
                consumer.snapshot().publicId(),
                binding.path("publication"));
    }

    private JsonNode sessions(ExperienceConsumers.Consumer consumer, ExperienceDirectoryQuery query)
            throws Exception {
        var directory = directory(consumer);
        return resources.db.tx(
                c -> {
                    var out = ConfigurationStore.JSON.createObjectNode();
                    if (query != null)
                        out.put("total", directory.total(c))
                                .put("page", query.page())
                                .put("pageSize", query.pageSize());
                    var items = out.putArray("items");
                    long offset = query == null ? 0 : query.offset();
                    int size = query == null ? 100 : query.pageSize();
                    for (var row : directory.page(c, offset, size)) {
                        var item = items.addObject().put("createdAt",
                                Instant.ofEpochMilli(number(row, "created_at")).toString());
                        if (row.get("session_id") != null) {
                            item.put("sessionId", text(row, "session_id"))
                                    .put("experienceVersion", text(row, "publication_no"));
                        } else {
                            var b = checked(row, consumer);
                            item.put("sessionId", b.get("sessionId").asText())
                                    .put("experienceVersion", b.at("/publication/version").asText());
                        }
                    }
                    return out;
                });
    }

    private record Turn(ExperienceApplications.Snapshot snapshot, String sessionId,
            First first, Map<String, Object> policy) {}

    private Turn resolve(ExperienceConsumers.Consumer consumer, JsonNode input, String key) throws Exception {
        return resolve(consumer, input.path("sessionId").asText(null), input, key);
    }

    private Turn resolve(ExperienceConsumers.Consumer consumer, String session, JsonNode input, String key)
            throws Exception {
        boolean first = session == null;
        var directory = directory(consumer);
        var current = consumer.snapshot();
        var owner = current.owner().principal();
        String id = first ? ExperienceConsumers.identifier(KIND, Passwords.digest(
                consumer.runtimePrincipal() + ":" + current.experienceId() + ":" + key))
                : RequestFields.experienceSession(session);
        String digest = first ? Passwords.digest(json(input)) : null;
        return resources.db.read(c -> {
            var row = directory.turn(c, owner, current.publication(), id, first);
            JsonNode bound = null;
            if (row.get("binding_id") != null) {
                if (first && !digest.equals(text(row, "first_hash"))) throw fail(409, "IDEMPOTENCY_CONFLICT");
                bound = ExperiencePins.bound(c, directory, consumer, row);
            } else if (!first || yes(row, "prior_attempt")) {
                var old = directory.legacy(c, id, first);
                if (old == null) throw first ? fail(409, "SESSION_PROVISIONING_RESULT_UNKNOWN")
                        : fail(404, "EXPERIENCE_SESSION_NOT_FOUND");
                bound = checked(old, consumer);
                if (first && !digest.equals(bound.path("firstRequestHash").textValue()))
                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                if (!bound.hasNonNull("sessionId")) throw fail(409, "SESSION_PROVISIONING_RESULT_UNKNOWN");
                row = directory.turn(c, owner, bound.path("publication"), id, false);
            }
            var snapshot = bound == null ? current : fixed(consumer, bound);
            String sessionId = bound == null ? null : bound.path("sessionId").textValue();
            var create = sessionId != null ? null : new First(directory, id, digest, bound != null,
                    snapshot.publication(), owner, consumer.previewSessionHash(),
                    consumer.expiresAt(), Accounts.SESSION_IDLE_MS);
            return new Turn(snapshot, sessionId, create, row);
        });
    }

    JsonNode send(ExperienceConsumers.Consumer consumer, JsonNode input, String key)
            throws Exception {
        runtime();
        if ("preview".equals(consumer.identityKind())) JdbcTiming.mark(TurnPhase.AUTH);
        fields(input, "input", "sessionId", "fileAccess", "attachments");
        String text = required(input, "input", 32768);
        RequestFields.requestKey(key);
        var files = execution.files(input);
        var turn = resolve(consumer, input, key);
        var snapshot = turn.snapshot();
        var grant = grant(snapshot, consumer);
        var session = execution.experience(grant, consumer.runtimePrincipal(), turn.sessionId(),
                turn.first(), turn.policy(), files);
        var result =
                (ObjectNode)
                        execution.send(session, text, ConfigurationStore.hash("experience-turn:" + key), files,
                                grant.knowledgeMember(consumer.runtimePrincipal()),
                                "preview".equals(consumer.identityKind()));
        JdbcTiming.mark(TurnPhase.ACK);
        result.set("presentation", snapshot.publication().path("presentation"));
        return result;
    }

    JsonNode session(ExperienceConsumers.Consumer consumer, String id) throws Exception {
        runtime();
        var b = binding(consumer, id);
        var fixed = fixed(consumer, b);
        var out = ConfigurationStore.JSON.createObjectNode().put("sessionId", id);
        out.set("presentation", fixed.publication().path("presentation"));
        out.set("runs", node(execution.runs(grant(fixed, consumer), consumer.runtimePrincipal(), id)));
        return out;
    }

    JsonNode managementSession(ExperienceConsumers.Consumer consumer, String id) throws Exception {
        runtime();
        var b = binding(consumer, id);
        var fixed = fixed(consumer, b);
        var out = ConfigurationStore.JSON.createObjectNode().put("sessionId", id);
        out.set("presentation", fixed.publication().path("presentation"));
        out.set("runs", execution.managementRuns(grant(fixed, consumer), consumer.runtimePrincipal(), id));
        return out;
    }

    public HttpApi.Result handle(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (!owns(path)) return null;
        x.getResponseHeaders().set("Cache-Control", "no-store");
        String origin = x.getRequestHeaders().getFirst("Origin");
        if (!method.equals("GET")
                && (!"1".equals(x.getRequestHeaders().getFirst("X-Studio-Request"))
                        || origin == null)) throw fail(403, "EXPERIENCE_ORIGIN_REQUIRED");
        var c = consumers.authenticate(x.getRequestHeaders().getFirst("Authorization"), origin);
        var icon =
                ChannelIcons.handle(
                        x,
                        "/api/mobile/experience-channel",
                        icons,
                        c.snapshot().owner(),
                        c.snapshot().publication().path("presentation"),
                        session -> binding(c, session).at("/publication/presentation"));
        if (icon != null) return icon;
        var files = ChannelFiles.handle(
                x, "/api/mobile/experience-channel",
                execution == null ? null : execution.sessionFiles(),
                () -> execution.currentFiles(grant(c.snapshot(), c), c.runtimePrincipal()),
                c.runtimePrincipal(),
                session -> {
                    var snapshot = fixed(c, binding(c, session));
                    runtime();
                    execution.session(grant(snapshot, c), c.runtimePrincipal(), session);
                });
        if (files != null) return files;
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        String[] p = path.split("/");
        if (p.length == 5) {
            if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
            if (p[4].equals("presentation") && method.equals("GET"))
                return HttpApi.ok(c.snapshot().publication().path("presentation"));
            if (p[4].equals("sessions") && method.equals("GET")) return HttpApi.ok(sessions(c, null));
            if (p[4].equals("runs") && method.equals("POST"))
                return new HttpApi.Result(
                        202,
                        send(
                                c,
                                HttpApi.body(x, ChannelFiles.MAX_BODY),
                                x.getRequestHeaders().getFirst("Idempotency-Key")));
        }
        if (p.length >= 6 && p[4].equals("sessions")) {
            String sid = RequestFields.experienceSession(p[5]);
            if (p.length == 6 && method.equals("GET")) {
                if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
                return HttpApi.ok(session(c, sid));
            }
            var turn = resolve(c, sid, null, null);
            var fixed = turn.snapshot();
            runtime();
            if (p.length == 7) {
                if (!Set.of("runId", "after").containsAll(query.keySet()))
                    throw fail(400, "INVALID_QUERY");
                String run = query.get("runId");
                if (run != null) RequestFields.uuid(run);
                if (p[6].equals("events") && method.equals("GET")) {
                    var grant = grant(fixed, c);
                    var after = query.getOrDefault("after", "0");
                    if (HttpApi.acceptsEvents(x.getRequestHeaders())) {
                        String authorization = x.getRequestHeaders().getFirst("Authorization");
                        return HttpApi.ok(execution.stream(grant, c.runtimePrincipal(), sid, turn.policy(), run, after, () -> {
                            var current = consumers.authenticate(authorization, origin);
                            if (!c.runtimePrincipal().equals(current.runtimePrincipal())
                                    || !grant.equals(grant(fixed(current, binding(current, sid)), current)))
                                throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
                        }));
                    }
                    return HttpApi.ok(execution.publicEvents(grant, c.runtimePrincipal(), sid, after, run));
                }
                if (run == null) throw fail(400, "RUN_ID_REQUIRED");
                if (p[6].equals("approval") && method.equals("POST")) {
                    if (!"preview".equals(c.identityKind())) throw fail(403, "SCRIPT_NOT_AUTHORIZED");
                    x.getResponseHeaders().set("Cache-Control","no-store");
                    return HttpApi.ok(execution.approval(grant(fixed, c), c.runtimePrincipal(), sid, run, HttpApi.body(x)));
                }
                if (p[6].equals("cancel") && method.equals("POST")) {
                    fields(HttpApi.body(x));
                    return HttpApi.ok(
                            execution.cancel(grant(fixed, c), c.runtimePrincipal(), sid, run));
                }
            }
        }
        throw fail(404, "EXPERIENCE_CHANNEL_ROUTE_NOT_FOUND");
    }

    public HttpApi.Result management(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.matches("/api/studio/experiences/[^/]+/preview/sessions(/[^/]+(/evidence)?)?"))
            return null;
        if (!x.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        String[] p = path.split("/");
        String rawQuery = x.getRequestURI().getRawQuery();
        if (p.length != 7 && rawQuery != null) throw fail(400, "INVALID_QUERY");
        var query = rawQuery == null ? null
                : ExperienceDirectoryQuery.previewSessions(HttpApi.query(rawQuery));
        String id = RequestFields.uuid(p[4]);
        resources.db.read(c -> {
            WorkspaceScope.access(c, actor);
            return ExperienceCredentials.draft(c, actor.principal(), id);
        });
        var snapshot =
                new ExperienceApplications.Snapshot(
                        actor, id, id, ConfigurationStore.JSON.createObjectNode());
        var consumer =
                new ExperienceConsumers.Consumer(
                        ExperienceConsumers.previewConsumerId(actor, id),
                        "preview",
                        snapshot,
                        "",
                        Long.MAX_VALUE,
                        actor.sessionHash());
        if (p.length == 7) return HttpApi.ok(sessions(consumer, query));
        String sid = RequestFields.experienceSession(p[7]);
        if (p.length == 8) return HttpApi.ok(managementSession(consumer, sid));
        var bound = binding(consumer, sid);
        runtime();
        return HttpApi.ok(
                execution.evidence(
                        grant(fixed(consumer, bound), consumer), consumer.runtimePrincipal(), sid));
    }
}
