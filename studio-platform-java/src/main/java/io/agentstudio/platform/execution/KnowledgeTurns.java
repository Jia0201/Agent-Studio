package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** Short-lived model context. Only scoped source pointers go into delivery receipts. */
final class KnowledgeTurns {
    static final String PREFIX = "[[studio-kb:";
    private static final Pattern MARKER = Pattern.compile(
            "^" + Pattern.quote(PREFIX) + "([a-f0-9]{64}):([1-9][0-9]{0,4})]]\n");
    private static final long TTL = Duration.ofMinutes(5).toNanos();
    private final Jdbc db;
    private final ConfigurationStore store;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Pending> pending = new LinkedHashMap<>();

    @FunctionalInterface
    interface History {
        JsonNode events() throws Exception;
    }

    private static final class Recall {
        KnowledgeEvidence evidence;
        final String retryQuery, previous;
        boolean offered, attempted;

        Recall(KnowledgeEvidence evidence, String retryQuery, String previous) {
            this.evidence = evidence;
            this.retryQuery = retryQuery;
            this.previous = retryQuery.isEmpty() ? "" : previous;
        }
    }

    private record Pending(WorkspacePrincipal member, WorkspacePrincipal consumer,
            String session, String key, String scope, String question,
            JsonNode pins, Recall recall, long created) {
        @Override public String toString() { return "Pending[redacted]"; }
    }

    KnowledgeTurns(Jdbc db, ConfigurationStore store) {
        this.db = db;
        this.store = store;
    }

    String prepare(WorkspacePrincipal member, WorkspacePrincipal consumer, JsonNode link,
            String requestKey, String question, ObjectNode metadata, JsonNode saved) throws Exception {
        return prepare(member, consumer, link, requestKey, question, metadata, saved, null);
    }

    String prepare(WorkspacePrincipal member, WorkspacePrincipal consumer, JsonNode link,
            String requestKey, String question, ObjectNode metadata, JsonNode saved, History history)
            throws Exception {
        if (saved == null) return question;
        var pins = ConfigurationStore.knowledgeBindings(saved.path("definition"));
        if (pins.isEmpty()) return question;
        if (member == null) throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        if (store.knowledge() == null) throw fail(503, "KNOWLEDGE_UNAVAILABLE");
        if (question.length() + PREFIX.length() + 68 + Integer.toString(question.length()).length() > 32768)
            throw fail(400, "KNOWLEDGE_MESSAGE_TOO_LONG");
        String scope = DefinitionCompiler.knowledgeScope(member, saved);
        String session = link.path("id").asText();
        String previous = "";
        if (history != null && member.equals(consumer) && followup(question)) {
            try {
                previous = previous(member, session, scope, history.events());
            } catch (InterruptedException stopped) {
                throw stopped;
            } catch (Exception unavailable) {
                // Missing history proof can never grant access to a previous input.
                previous = "";
            }
        }
        var evidence = KnowledgeEvidence.collect(pins, store.knowledge().search(member, pins, question, previous));
        String retry = evidence.sources().isEmpty() ? compact(question) : "";
        var turn = new Pending(member, consumer, session, requestKey, scope,
                ConfigurationStore.hash(question), pins, new Recall(evidence, retry, previous), System.nanoTime());
        var bytes = new byte[32];
        random.nextBytes(bytes);
        var id = HexFormat.of().formatHex(bytes);
        synchronized (pending) {
            pending.values().removeIf(p -> System.nanoTime() - p.created() >= TTL);
            if (pending.size() >= 512) throw fail(503, "KNOWLEDGE_BUSY");
            pending.put(id, turn);
        }
        metadata.put("knowledgeTurn", id).put("questionSha256", turn.question()).put("knowledgeScope", scope);
        return PREFIX + id + ":" + question.length() + "]]\n" + question;
    }

    private static final Pattern FOLLOWUP = Pattern.compile(
            "^(?:它|他|她|其余|其中|这(?:个|项|种|些|一|里)|那(?:么|个|项|种|些|一|里)|上述|前者|后者|"
                    + "上面|之前|刚才|接着|继续|还有|另外呢|具体呢|再说|再详细|那(?=.{1,80}呢)|"
                    + "(?i:what about|how about|and what|then|what else|does it|can it|is it|"
                    + "tell me more|that|those|these|which one)\\b)");
    private static final Pattern INTRO = Pattern.compile(
            "^(?:请问|请|麻烦|能否|能不能|可以|帮(?:我|忙)|查(?:一下|询一下|询)|检索一下|"
                    + "搜索一下|介绍一下|告诉我|根据知识库|在知识库中|(?i:please|can you|could you|tell me about)\\b)"
                    + "[\\s，,：:]*");
    private static final Pattern OUTRO = Pattern.compile(
            "(?:是(?:什么|多少|多久)|有哪些|怎么规定的|有何规定|的具体内容|的详细信息)$");

    static boolean followup(String question) {
        String text = question.strip();
        return text.length() <= 160 && (FOLLOWUP.matcher(text).find()
                || text.length() <= 36 && text.matches(".+呢[？?。！!]*"));
    }

    // The broker, not a caller-supplied query, determines the only permitted second lookup.
    static String compact(String question) {
        if (question.length() > 512 || question.contains("\n")) return "";
        String plain = question.strip().replaceFirst("[？?。！!]+$", "").strip();
        String query = plain;
        for (int i = 0; i < 5; i++) {
            String next = INTRO.matcher(query).replaceFirst("");
            if (next.equals(query)) break;
            query = next;
        }
        query = OUTRO.matcher(query).replaceFirst("").strip();
        if (query.equals(plain) || query.codePointCount(0, query.length()) < 2
                || query.codePoints().noneMatch(Character::isLetterOrDigit)) return "";
        return query;
    }

    private String previous(WorkspacePrincipal principal, String session, String scope, JsonNode events)
            throws Exception {
        var timeline = LegacyExecutionProjection.ordered(events);
        JsonNode latest = null, start = null;
        for (var item : timeline) {
            if (!LegacyExecutionProjection.root(item)) continue;
            switch (LegacyExecutionProjection.type(item)) {
                case "user.message" -> latest = item;
                case "session.run_started" -> start = item;
                default -> {}
            }
        }
        if (start == null || latest == null || LegacyExecutionProjection.inputEvent(timeline, start) != latest)
            return "";
        String question = latest.at("/payload/text").asText("");
        if (question.isBlank() || question.length() > 512 || question.contains(PREFIX)) return "";
        String hash = ConfigurationStore.hash(question);
        String run = start.at("/payload/run_id").asText();
        for (var receipt : receipts(principal, session).values()) {
            if (!hash.equals(receipt.at("/studio/questionSha256").asText())
                    || !scope.equals(receipt.at("/studio/knowledgeScope").asText())
                    || !matches(receipt, "inputEventId", latest.get("id"))
                    || !matches(receipt, "inputEventSeq", latest.get("seq"))
                    || !run.equals(receipt.path("runId").asText(run))) continue;
            var checked = new HashSet<List<String>>();
            for (var source : receipt.at("/studio/knowledgeSources"))
                if (checked.add(document(source)) && !visible(principal, source)) return "";
            return question;
        }
        return "";
    }

    String resolve(JsonNode modelPin, JsonNode request) throws Exception {
        return resolveContext(modelPin, request).path("context").textValue();
    }

    ObjectNode resolveContext(JsonNode modelPin, JsonNode request) throws Exception {
        Pending turn;
        synchronized (pending) {
            pending.values().removeIf(p -> System.nanoTime() - p.created() >= TTL);
            turn = pending.get(request.path("turnId").asText());
        }
        var owner = modelPin.path(modelPin.has("source") ? "source" : "owner");
        if (turn == null || !turn.scope().equals(modelPin.path("studioKnowledge").asText())
                || !turn.member().tenantId().equals(owner.path("tenantId").asText())
                || !turn.member().workspaceId().equals(owner.path("workspaceId").asText())
                || !turn.member().userId().equals(owner.path("userId").asText())
                || !turn.question().equals(request.path("questionSha256").asText()))
            throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        var recall = turn.recall();
        synchronized (recall) {
            store.knowledge().require(turn.member(), turn.pins());
            String turnId = request.path("turnId").asText();
            if (request.path("retry").asBoolean()) {
                if (!recall.offered) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                if (!recall.attempted) {
                    // Release the receipt lock before calling the knowledge service.
                    db.tx(c -> delivery(c, turn.consumer(), turn.session(), turn.key(), turnId));
                    recall.attempted = true;
                    try {
                        var hits = store.knowledge().search(turn.member(), turn.pins(),
                                recall.retryQuery, recall.previous);
                        recall.evidence = KnowledgeEvidence.collect(turn.pins(), hits);
                    } catch (ConfigurationStore.Failure failure) {
                        if (failure.status < 500) throw failure;
                        // A failed optional lookup retains the conservative empty context.
                    }
                    store.knowledge().require(turn.member(), turn.pins());
                }
            }
            if (System.nanoTime() - turn.created() >= TTL) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            var evidence = recall.evidence;
            var checked = new HashSet<List<String>>();
            for (var source : evidence.sources())
                if (checked.add(document(source)) && !visible(turn.member(), source))
                    throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            saveSources(turn, turnId, evidence.sources());
            var response = JSON.createObjectNode().put("context", evidence.context());
            if (!recall.retryQuery.isEmpty() && !recall.attempted) {
                recall.offered = true;
                response.put("retrySuggested", true);
            }
            return response;
        }
    }

    private void saveSources(Pending turn, String turnId, ArrayNode sources) throws Exception {
        // Model resolution may race the upstream ACK. Both update the same locked receipt.
        db.tx(c -> {
            var p = turn.consumer();
            var receipt = delivery(c, p, turn.session(), turn.key(), turnId);
            var studio = (ObjectNode) receipt.get("studio");
            if (!studio.has("knowledgeSources") || studio.path("knowledgeSources").isEmpty() && !sources.isEmpty()) {
                studio.set("knowledgeSources", sources);
                if (Jdbc.update(c, "UPDATE studio_agent_delivery_view SET receipt_json=? WHERE"
                                + " tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?",
                        Jdbc.document(c, JSON.writeValueAsString(receipt)),
                        p.tenantId(), p.workspaceId(), p.userId(), turn.session(), turn.key()) != 1)
                    throw fail(409, "KNOWLEDGE_DELIVERY_MISMATCH");
            }
            return null;
        });
    }

    static JsonNode delivery(Connection c, WorkspacePrincipal principal, String session, String key,
            String turn) throws Exception {
        var row = Jdbc.one(c, "SELECT receipt_json FROM studio_agent_delivery_view"
                + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?"
                + " AND delivery_status IN ('dispatching','acknowledged') FOR UPDATE",
                principal.tenantId(), principal.workspaceId(), principal.userId(), session, key);
        if (row == null || row.get("receipt_json") == null)
            throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        var receipt = JSON.readTree(Jdbc.text(row, "receipt_json"));
        if (!turn.equals(receipt.at("/studio/knowledgeTurn").asText()))
            throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        return receipt;
    }

    private static List<String> document(JsonNode source) {
        return List.of(source.path("baseId").asText(), source.path("baseRevision").asText(),
                source.path("documentId").asText(), source.path("revision").asText());
    }

    private boolean visible(WorkspacePrincipal principal, JsonNode source) throws Exception {
        var base = JSON.createObjectNode().put("id", source.path("baseId").asText())
                .put("revision", source.path("baseRevision").asText());
        return store.knowledge().visible(principal, base, source.path("documentId").asText(),
                source.path("revision").asText());
    }

    static JsonNode publicReceipt(JsonNode receipt) {
        if (receipt.path("studio") instanceof ObjectNode studio)
            studio.remove(List.of("knowledgeTurn", "questionSha256", "knowledgeScope", "knowledgeSources", "python", "nativeTurn"));
        return receipt;
    }

    private Map<String, JsonNode> receipts(WorkspacePrincipal principal, String session)
            throws Exception {
        var records = new HashMap<String, JsonNode>();
        var rows = db.read(c -> Jdbc.rows(c,
                "SELECT receipt_json FROM studio_agent_delivery_view"
                        + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?"
                        + " AND delivery_status='acknowledged' AND receipt_json IS NOT NULL",
                principal.tenantId(), principal.workspaceId(), principal.userId(), session));
        for (var row : rows) {
            var receipt = JSON.readTree(Jdbc.text(row, "receipt_json"));
            var studio = receipt.path("studio");
            if (studio.hasNonNull("knowledgeTurn") && studio.has("knowledgeSources"))
                records.put(studio.path("knowledgeTurn").asText() + studio.path("questionSha256").asText(),
                        receipt);
        }
        return records;
    }

    // A model- or runtime-supplied citation can never supply its own document pointer.
    void project(WorkspacePrincipal principal, String session, JsonNode events) throws Exception {
        var questions = new IdentityHashMap<JsonNode, String>();
        for (var item : events) {
            if (!(item instanceof ObjectNode event)) continue;
            event.remove("studioKnowledge");
            if (!(event.path("payload") instanceof ObjectNode payload)) continue;
            var text = payload.path("text").asText("");
            if (text.startsWith(NativeToolTurns.PREFIX)) {
                text = NativeToolTurns.strip(text);
                payload.put("text", text);
            }
            var marker = MARKER.matcher(text);
            if (!marker.find()) continue;
            String question = text.substring(marker.end());
            payload.put("text", question);
            if (store.knowledge() == null || !"user.message".equals(LegacyExecutionProjection.type(event)))
                continue;
            if (question.length() != Integer.parseInt(marker.group(2))) continue;
            questions.put(event, marker.group(1) + ConfigurationStore.hash(question));
        }
        if (questions.isEmpty()) return;
        Map<String, JsonNode> records = null;
        var checked = new HashMap<List<String>, Boolean>();
        JsonNode input = null;
        String run = "";
        var timeline = LegacyExecutionProjection.ordered(events);
        for (var item : timeline) {
            var type = LegacyExecutionProjection.type(item);
            if (type.equals("session.run_started")) {
                input = LegacyExecutionProjection.inputEvent(timeline, item);
                run = item.at("/payload/run_id").asText();
            }
            if (!(input instanceof ObjectNode event) || !questions.containsKey(input)
                    || !LegacyExecutionProjection.root(item)
                    || !run.equals(item.at("/payload/run_id").asText(run))) continue;
            if (!type.equals("agent.message")) continue;
            event.remove("studioKnowledge");
            var answer = item.at("/payload/text").asText("");
            if (!answer.contains("[")) continue;
            if (records == null) records = receipts(principal, session);
            var receipt = records.get(questions.get(input));
            if (receipt == null || !matches(receipt, "inputEventId", event.get("id"))
                    || !matches(receipt, "inputEventSeq", event.get("seq"))
                    || !run.equals(receipt.path("runId").asText(run))) continue;
            var visible = JSON.createArrayNode();
            for (var source : receipt.at("/studio/knowledgeSources")) {
                if (!answer.contains("[" + source.path("number").asInt() + "]")) continue;
                var key = document(source);
                if (!checked.containsKey(key)) checked.put(key, visible(principal, source));
                if (checked.get(key)) {
                    ObjectNode copy = source.deepCopy();
                    copy.remove("baseRevision");
                    visible.add(copy);
                }
            }
            if (!visible.isEmpty()) event.set("studioKnowledge", visible);
        }
    }

    private static boolean matches(JsonNode receipt, String key, JsonNode actual) {
        return !receipt.hasNonNull(key) || actual != null && receipt.path(key).asText().equals(actual.asText());
    }

    static void citations(JsonNode message, String answer, ObjectNode run) {
        if (answer == null) return;
        var cited = JSON.createArrayNode();
        for (var source : message.path("studioKnowledge"))
            if (answer.contains("[" + source.path("number").asInt() + "]")) cited.add(source);
        if (!cited.isEmpty()) run.set("citations", cited);
    }
}
