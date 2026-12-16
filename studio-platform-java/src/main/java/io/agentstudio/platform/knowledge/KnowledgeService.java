package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.KnowledgeAccess;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Hit;
import io.agentstudio.platform.resources.KnowledgeScripts;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Semaphore;

/** All clients, including execution, resolve current membership and live versions before lookup. */
public final class KnowledgeService implements KnowledgeAccess {
    public static final int MAX_BASE64_CHARS = ((KnowledgeEngine.MAX_FILE_BYTES + 2) / 3) * 4;
    private final KnowledgeStore store;
    private final KnowledgeFiles files;
    private final KnowledgeScripts scripts;
    private final Semaphore imports = new Semaphore(2);
    private final Map<String, ContractValidator> contracts;
    private final KnowledgeIndexes indexes = new KnowledgeIndexes();

    public KnowledgeService(
            Resources resources, SkillPackagesApi.Blobs blobs, KnowledgeScripts scripts) {
        store = new KnowledgeStore(resources);
        files = new KnowledgeFiles(resources, blobs);
        this.scripts = scripts;
        var validators = new HashMap<String, ContractValidator>();
        for (String name :
                List.of("create", "upload", "uploadMetadata", "search", "analyze", "bindings"))
            validators.put(name, new ContractValidator("knowledge.v1.schema.json", name));
        contracts = Map.copyOf(validators);
    }

    private void check(String type, JsonNode input) {
        if (!contracts.get(type).valid(input)) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
    }

    @Override
    public ArrayNode catalog(WorkspacePrincipal p) throws Exception {
        return store.list(store.actor(p), false);
    }

    @Override
    public void require(WorkspacePrincipal p, JsonNode pins) throws Exception {
        if (pins == null || pins.isMissingNode()) return;
        check("bindings", pins);
        if (pins.isEmpty()) return;
        var actor = store.actor(p);
        var seen = new HashSet<String>();
        store.resources.db.read(
                c -> {
                    for (var pin : pins) {
                        String id = pin.path("id").asText();
                        if (!seen.add(id)
                                || !store.base(c, actor, id, false)
                                        .revision()
                                        .equals(pin.path("revision").asText()))
                            throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                    }
                    return null;
                });
    }

    @Override
    public boolean visible(WorkspacePrincipal p, JsonNode pin, String docId, String docRevision)
            throws Exception {
        return store.visible(p, pin, docId, docRevision);
    }

    public JsonNode directory(Actor actor) throws Exception {
        var result = JSON.createObjectNode().put("sandboxEnabled", scripts != null);
        result.set("items", store.list(actor, true));
        result.set("scripts", scripts == null ? JSON.createArrayNode() : scripts.list(actor));
        return result;
    }

    public JsonNode create(Actor actor, String key, JsonNode input) throws Exception {
        check("create", input);
        String name = required(input, "name", 80);
        if (name.chars().anyMatch(Character::isISOControl))
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        var config =
                JSON.createObjectNode()
                        .put("name", name)
                        .put("description", input.path("description").asText("").strip());
        return store.create(actor, key, input, config);
    }

    public JsonNode detail(Actor actor, String id) throws Exception {
        return store.snapshot(actor, id).view(actor);
    }

    public JsonNode document(Actor actor, String id, String docId) throws Exception {
        var file = store.snapshot(actor, id).doc(docId);
        var result = JSON.createObjectNode();
        result.set("document", file.view());
        var chunks = result.putArray("chunks");
        for (var entry : files.entries(file)) chunks.add(JSON.valueToTree(entry.chunk()));
        return result;
    }

    public record Download(String name, byte[] content) {}

    public Download original(Actor actor, String id, String docId) throws Exception {
        var doc = store.snapshot(actor, id).doc(docId);
        return new Download(doc.data().path("name").asText(), files.original(doc));
    }

    private static String segment(String raw) {
        if (raw.isBlank()
                || !raw.equals(raw.strip())
                || raw.startsWith(".")
                || raw.indexOf('\\') >= 0
                || raw.indexOf('/') >= 0
                || raw.chars().anyMatch(Character::isISOControl))
            throw fail(400, "KNOWLEDGE_INVALID_PATH");
        return raw;
    }

    public record Upload(JsonNode fields, byte[] binary) {
        @Override
        public String toString() {
            return "Upload[redacted]";
        }
    }

    @FunctionalInterface
    public interface UploadSource {
        Upload read() throws Exception;
    }

    public JsonNode upload(Actor actor, String id, String key, JsonNode input) throws Exception {
        return upload(actor, id, key, () -> new Upload(input, null));
    }

    private byte[] decode(JsonNode input) {
        String raw = input.path("contentBase64").asText();
        if (raw.length() > MAX_BASE64_CHARS) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
        check("upload", input);
        try {
            if (raw.length() % 4 != 0) throw fail(400, "KNOWLEDGE_FILE_INVALID");
            byte[] bytes = Base64.getDecoder().decode(raw);
            // The decoder validates the alphabet. Only the final quartet can have unused bits.
            if (raw.endsWith("=")) {
                int trailer = raw.endsWith("==") ? 1 : 2;
                String canonical =
                        Base64.getEncoder()
                                .encodeToString(
                                        Arrays.copyOfRange(
                                                bytes, bytes.length - trailer, bytes.length));
                if (!raw.endsWith(canonical)) throw fail(400, "KNOWLEDGE_FILE_INVALID");
            }
            return bytes;
        } catch (IllegalArgumentException e) {
            throw fail(400, "KNOWLEDGE_FILE_INVALID");
        }
    }

    public JsonNode upload(Actor actor, String id, String key, UploadSource source)
            throws Exception {
        if (!imports.tryAcquire()) throw fail(429, "KNOWLEDGE_IMPORT_BUSY");
        try {
            var state = store.snapshot(actor, id);
            if (!state.base().manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
            var upload = source.read();
            var fields = upload.fields();
            if (upload.binary() != null) check("uploadMetadata", fields);
            byte[] bytes = upload.binary() != null ? upload.binary() : decode(fields);
            if (bytes.length > KnowledgeEngine.MAX_FILE_BYTES)
                throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
            String name = segment(fields.path("name").asText());
            String folder = fields.path("folder").asText("");
            if (!folder.isEmpty()) for (String part : folder.split("/", -1)) segment(part);
            // Use the same small idempotency payload for raw and JSON uploads.
            String digest =
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            var input =
                    JSON.createObjectNode()
                            .put("name", name)
                            .put("folder", folder)
                            .put("digest", digest);
            var receipt = store.priorUpload(actor, id, key, input);
            if (receipt != null) return receipt;
            KnowledgeStore.admissible(state, actor, input);
            files.available();
            List<KnowledgeEngine.Chunk> chunks;
            try {
                chunks = KnowledgeEngine.parse(name, bytes);
            } catch (IllegalArgumentException e) {
                String code = e.getMessage();
                if (code == null || !code.matches("KNOWLEDGE_[A-Z_]+"))
                    code = "KNOWLEDGE_FILE_INVALID";
                throw fail(
                        code.endsWith("TOO_LARGE") || code.equals("KNOWLEDGE_INDEX_LIMIT")
                                ? 413
                                : 422,
                        code);
            }
            byte[] index = KnowledgeFiles.encode(chunks);
            var stats =
                    KnowledgeIndexes.build(
                            chunks.stream().map(chunk -> new Entry(id, name, chunk)).toList());
            var data =
                    JSON.createObjectNode()
                            .put("name", name)
                            .put("folder", folder)
                            .put("baseId", id)
                            .put("objectId", id())
                            .put("size", bytes.length)
                            .put("indexBytes", index.length)
                            .put("terms", stats.termCount())
                            .put("postings", stats.postingCount())
                            .put("normalizedLength", stats.normalizedLength())
                            .put("chunkCount", chunks.size())
                            .put("digest", digest);
            KnowledgeStore.admissible(state, actor, data);
            files.write(data, "original", bytes);
            files.write(data, "index", index);
            var result = store.add(actor, key, input, data);
            indexes.invalidate(id);
            return result;
        } finally {
            imports.release();
        }
    }

    public JsonNode delete(Actor actor, String id, String docId, String key) throws Exception {
        var result = store.delete(actor, key, id, docId);
        indexes.invalidate(id);
        return result;
    }

    public JsonNode analyze(Actor actor, String id, String docId, String key, JsonNode input)
            throws Exception {
        check("analyze", input);
        if (scripts == null) throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        var file = store.snapshot(actor, id).doc(docId);
        var entries = files.entries(file);
        int start = input.path("startIndex").asInt(), end = start + input.path("count").asInt();
        if (end > entries.size()) throw fail(400, "KNOWLEDGE_RANGE_INVALID");
        var scriptInput =
                JSON.createObjectNode()
                        .put("question", input.path("question").asText())
                        .put("name", file.data().path("name").asText())
                        .put("revision", file.revision());
        var chunks = scriptInput.putArray("chunks");
        for (var entry : entries.subList(start, end)) chunks.add(JSON.valueToTree(entry.chunk()));
        var result =
                scripts.run(
                        actor,
                        key,
                        input,
                        scriptInput,
                        file.version(),
                        c -> {
                            var current = store.snapshot(c, actor, id, false).doc(docId);
                            if (!current.version().equals(file.version()))
                                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                            return null;
                        });
        return result;
    }

    public JsonNode test(Actor actor, String id, JsonNode input) throws Exception {
        check("search", input);
        long start = System.nanoTime();
        boolean hybrid = !"text".equals(input.path("mode").asText());
        var snapshot = store.snapshot(actor, id);
        var result = JSON.createObjectNode().put("mode", hybrid ? "hybrid" : "text");
        result.set(
                "hits",
                hits(
                        snapshot,
                        required(input, "query", 500),
                        hybrid,
                        input.path("limit").asInt(5)));
        return result.put("tookMs", (System.nanoTime() - start) / 1000000);
    }

    private ArrayNode hits(
            KnowledgeStore.Snapshot snapshot, String query, boolean hybrid, int limit)
            throws Exception {
        var out = JSON.createArrayNode();
        for (Hit hit : indexes.index(snapshot, files).search(query, hybrid, limit)) {
            var entry = hit.entry();
            var doc = snapshot.doc(entry.documentId());
            var item =
                    out.addObject()
                            .put("baseId", snapshot.base().id())
                            .put("documentId", doc.id())
                            .put("name", entry.filename())
                            .put("revision", doc.revision())
                            .put("score", hit.score())
                            .put("bm25", hit.bm25())
                            .put("similarity", hit.similarity())
                            .put("lexicalRank", hit.lexicalRank())
                            .put("characterRank", hit.characterRank())
                            .put("exact", hit.exact());
            item.set("chunk", JSON.valueToTree(entry.chunk()));
        }
        return out;
    }

    @Override
    public ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query)
            throws Exception {
        var result = JSON.createArrayNode();
        if (pins == null || pins.isMissingNode()) return result;
        check("bindings", pins);
        if (pins.isEmpty() || query == null || query.isBlank()) return result;
        var actor = store.actor(principal);
        String question = query.substring(0, Math.min(query.length(), 2048));
        var candidates = new ArrayList<JsonNode>();
        for (var pin : pins) {
            var snapshot = store.snapshot(actor, pin.path("id").asText());
            if (!snapshot.base().revision().equals(pin.path("revision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            hits(snapshot, question, true, 6).forEach(candidates::add);
        }
        candidates.sort(
                Comparator.comparing((JsonNode h) -> h.path("exact").asBoolean())
                        .thenComparingDouble(h -> h.path("score").asDouble())
                        .thenComparingDouble(h -> h.path("similarity").asDouble())
                        .thenComparingDouble(h -> h.path("bm25").asDouble())
                        .reversed());
        Set<String> seen = new HashSet<>();
        for (var candidate : candidates) {
            if (result.size() >= 6) break;
            if (seen.add(candidate.at("/chunk/text").asText())) result.add(candidate);
        }
        return result;
    }
}
