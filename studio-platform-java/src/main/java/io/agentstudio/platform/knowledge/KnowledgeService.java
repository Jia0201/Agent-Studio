package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.KnowledgeAccess;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.contracts.KnowledgeProtocol;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.resources.KnowledgeScripts;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Semaphore;

/** All clients, including execution, resolve current membership and live versions before lookup. */
public final class KnowledgeService implements KnowledgeAccess, AutoCloseable {
    public static final int MAX_BASE64_CHARS = ((KnowledgeProtocol.FILE_BYTES + 2) / 3) * 4;
    private final KnowledgeProcessing processing;
    private final KnowledgeRecords records;
    private final KnowledgeProtocol.Client<WorkspacePrincipal> client;
    private final KnowledgeStore store;
    private final KnowledgeFiles files;
    private final KnowledgeDocuments documents;
    private final KnowledgeBindings bindings;
    private final KnowledgeScripts scripts;
    private final Semaphore imports = new Semaphore(2);
    private final Map<String, ContractValidator> contracts;

    public KnowledgeService(Resources resources, SkillPackagesApi.Blobs blobs, KnowledgeScripts scripts,
            KnowledgeModels models, KnowledgeProtocol.Client<WorkspacePrincipal> client) {
        this.client = client;
        store = new KnowledgeStore(resources);
        records = new KnowledgeRecords(store, client);
        files = new KnowledgeFiles(resources, blobs);
        processing = new KnowledgeProcessing(store, files, models, client);
        bindings = new KnowledgeBindings(resources);
        documents = new KnowledgeDocuments(store, files, processing, client);
        this.scripts = scripts;
        var validators = new HashMap<String, ContractValidator>();
        for (String name :
                List.of("create", "edit", "editChunk", "upload", "uploadMetadata", "search", "saveRetrieval", "analyze", "bindings", "configure", "reindex", "original", "searchResult", "tasks", "recalls", "resume"))
            validators.put(name, new ContractValidator("knowledge.v1.schema.json", name));
        contracts = Map.copyOf(validators);
    }

    @Override
    public void close() {
        records.close();
        client.close();
    }

    public KnowledgeClient client() {
        return client instanceof KnowledgeClient remote ? remote : null;
    }

    private void checkResponse(String type, JsonNode output) {
        if (!contracts.get(type).valid(output)) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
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
        store.require(p, pins);
    }

    @Override
    public boolean visible(WorkspacePrincipal p, JsonNode pin, String docId, String docRevision)
            throws Exception {
        return store.visible(p, pin, docId, docRevision);
    }

    public JsonNode activity(Actor actor, String type, JsonNode input) throws Exception {
        if (!Set.of("tasks","recalls").contains(type)) throw fail(400,"KNOWLEDGE_INVALID_REQUEST");
        check(type, input);
        return type.equals("tasks") ? KnowledgeTasks.read(store, actor, input, processing.workerId(actor)) : records.read(actor, input);
    }

    public JsonNode directory(Actor actor) throws Exception {
        var result = JSON.createObjectNode().put("sandboxEnabled", scripts != null).put("recallPagination", true);
        result.set("items", store.list(actor, true));
        result.set("scripts", scripts == null ? JSON.createArrayNode() : scripts.list(actor));
        return result;
    }

    public JsonNode create(Actor actor, String key, JsonNode input) throws Exception {
        check("create", input);
        // An old library may also have no profile. Only opt in libraries created from now on.
        var config = metadata(input).put("visibility", input.path("visibility").asText("tenant"))
                .put("autoQueryDefaults", true);
        String publicId = input.path("knowledgeId").asText("").strip();
        if (publicId.codePointCount(0, publicId.length()) > 80
                || publicId.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                        || Character.getType(cp) == Character.SURROGATE))
            throw fail(400, "KNOWLEDGE_ID_INVALID");
        if (!publicId.isBlank()) config.put("knowledgeId", publicId);
        return store.create(actor, key, input, config);
    }

    public JsonNode edit(Actor actor, String id, String key, JsonNode input) throws Exception {
        check("edit", input);
        return store.edit(actor, id, key, input, metadata(input));
    }

    private static ObjectNode metadata(JsonNode input) {
        String name = required(input, "name", 80);
        if (name.chars().anyMatch(Character::isISOControl))
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        return JSON.createObjectNode().put("name", name)
                .put("description", input.path("description").asText("").strip());
    }

    public JsonNode bindings(Actor actor, String id) throws Exception {
        return bindings.list(actor, id);
    }

    public JsonNode detail(Actor actor, String id) throws Exception {
        var state = store.snapshot(actor, id);
        var result = state.view(actor);
        var settings = client.invoke("settings", actor.principal(), JSON.createObjectNode(), null);
        for (int i=0; i<state.files().size(); i++) {
            var file = state.files().get(i);
            if (KnowledgeProcessing.paused(store, file.index(), settings.path("workerId").asText("")))
                ((ObjectNode) result.path("documents").get(i)).put("indexStatus",
                        KnowledgeProcessing.compatible(state.base(),file) ? "paused" : "outdated");
        }
        result.set("processing", processing.view(actor, state, settings)
                .put("modelRerank", state.base().profile().has("rerank")));
        return result;
    }

    public JsonNode saveRetrieval(Actor actor, String id, String key, JsonNode input) throws Exception {
        check("saveRetrieval", input);
        if (input.has("queryProcessing")) processing.validateQueryModel(actor, store.snapshot(actor, id).base(), input);
        return store.mutations.once(actor, "knowledge/retrieval/" + id, key, input, c -> {
            var profile = store.base(c, actor, id, true).profile();
            var next = KnowledgePolicy.withRetrieval(profile, input, actor.userId());
            store.writeState(c, actor, KnowledgeStore.PROFILE, id, profile, next);
            return JSON.createObjectNode().put("saved", true);
        });
    }

    public JsonNode configure(Actor actor, String id, String key, JsonNode input) throws Exception {
        check("configure", input);
        return processing.configure(actor, id, key, input);
    }

    public JsonNode resume(Actor actor, String id, String doc, String key, JsonNode input) throws Exception {
        check("resume", input);
        return processing.resume(actor,id,doc,key,input);
    }

    public JsonNode reindex(Actor actor, String id, String doc, String key, JsonNode input) throws Exception {
        check("reindex", input);
        return revise(actor, id, doc, key, input, null);
    }

    public JsonNode editChunk(Actor actor, String id, String doc, String key, int index, JsonNode input) throws Exception {
        check("editChunk", input);
        return revise(actor, id, doc, key, input, index);
    }

    private JsonNode revise(Actor actor, String id, String doc, String key, JsonNode input, Integer index) throws Exception {
        if (!imports.tryAcquire()) throw fail(429, "KNOWLEDGE_IMPORT_BUSY");
        try {
            return documents.revise(actor, id, doc, key, input, index);
        } finally {
            imports.release();
        }
    }

    public byte[] picture(Actor actor, String id, String doc, int index) throws Exception {
        var state = store.snapshot(actor, id);
        return processing.artifacts.picture(state.base(), state.doc(doc), index);
    }

    /** A document's graph projection never returns full text, images, model pins or uncommitted features. */
    public JsonNode graph(Actor actor, String id, String docId) throws Exception {
        var state = store.snapshot(actor, id);
        var file = state.doc(docId);
        var revision = KnowledgeProcessing.chunkRevision(state.base(), file);
        var result = JSON.createObjectNode().put("id",docId).put("chunkRevision",revision);
        var chunks = result.putArray("chunks");
        var index = KnowledgeProcessing.active(state.base(), file);
        if (!index.has("featureBytes") && !file.data().has("annotationId")) return result;
        for (var entry : processing.artifacts.entries(state.base(), file).path("entries")) {
            var features = entry.path("enrichment");
            if (features.path("entities").isEmpty() && features.path("keywords").isEmpty()) continue;
            var chunk = chunks.addObject().put("index",entry.at("/chunk/index").asInt());
            for (var field : List.of("entities","keywords")) {
                var terms = chunk.putArray(field);
                for (var term : features.path(field)) if (term.isTextual() && !term.asText().isBlank())
                    terms.add(term.asText());
            }
        }
        var live = store.snapshot(actor, id);
        if (!revision.equals(KnowledgeProcessing.chunkRevision(live.base(), live.doc(docId))))
            throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        return result;
    }

    public JsonNode document(Actor actor, String id, String docId) throws Exception {
        var state = store.snapshot(actor, id);
        var file = state.doc(docId);
        var reply = processing.read(actor.principal(), new KnowledgeStore.Snapshot(state.base(), List.of(file)),
                "document", JSON.createObjectNode());
        var result = JSON.createObjectNode();
        result.set("document", KnowledgeProcessing.document(state.base(), file));
        result.set("chunks", reply.path("chunks"));
        checkResponse("original", result);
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

    public JsonNode upload(Actor actor, String id, String key, UploadSource source) throws Exception {
        return importSource(actor, id, key, source, false);
    }

    public JsonNode preview(Actor actor, String id, UploadSource source) throws Exception {
        return importSource(actor, id, null, source, true);
    }

    private JsonNode importSource(Actor actor, String id, String key, UploadSource source, boolean preview)
            throws Exception {
        if (!imports.tryAcquire()) throw fail(429, "KNOWLEDGE_IMPORT_BUSY");
        try {
            var state = store.snapshot(actor, id);
            if (!state.base().manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
            var upload = source.read();
            var fields = upload.fields();
            if (upload.binary() != null) check("uploadMetadata", fields);
            byte[] bytes = upload.binary() != null ? upload.binary() : decode(fields);
            if (bytes.length > KnowledgeProtocol.FILE_BYTES)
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
            if (fields.has("chunkMode")) input.set("chunkMode", fields.get("chunkMode"));
            if (fields.has("processing") && fields.has("chunkMode")) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            for (var field : List.of("processing", "profileRevision"))
                if (fields.has(field)) input.set(field, fields.get(field));
            if (!preview) {
                var receipt = store.prior(actor, "upload/" + id, key, input);
                if (receipt != null) return receipt;
                KnowledgeStore.admissible(state, actor, input);
                files.available();
            }
            if (input.has("profileRevision") && !input.get("profileRevision").asText()
                    .equals(state.base().profile().path("revision").asText("0")))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            processing.validateFile(actor, state.base(), input.path("processing"), preview);
            if (preview && input.has("processing")) return processing.preview(actor, state.base(), input, bytes);
            var parsed = documents.parse(actor, state.base(), input, bytes, null);
            if (preview) return parsed.preview();
            var index = KnowledgeFiles.encode(parsed.chunks());
            var data = input.deepCopy().put("baseId", id).put("objectId", id()).put("size", bytes.length);
            if (input.has("processing")) data.put("processingOwner", actor.userId());
            parsed.describe(data, index);
            KnowledgeStore.admissible(state, actor, data);
            files.write(data, "original", bytes);
            files.write(data, "index", index);
            var job = new KnowledgeProcessing.Job[1];
            var result = store.add(actor, key, input, data, job);
            processing.submit(job[0]);
            return result;
        } finally {
            imports.release();
        }
    }

    public JsonNode delete(Actor actor, String id, String docId, String key) throws Exception {
        var removed = new ArrayList<KnowledgeStore.Doc>();
        var result = store.delete(actor, key, id, docId, removed);
        processing.retire(actor, id, removed, docId == null);
        return result;
    }

    public JsonNode analyze(Actor actor, String id, String docId, String key, JsonNode input)
            throws Exception {
        check("analyze", input);
        if (scripts == null) throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        var state = store.snapshot(actor, id);
        var file = state.doc(docId);
        var entries = processing.artifacts.entries(state.base(), file).path("entries");
        int start = input.path("startIndex").asInt(), end = start + input.path("count").asInt();
        if (end > entries.size()) throw fail(400, "KNOWLEDGE_RANGE_INVALID");
        var scriptInput =
                JSON.createObjectNode()
                        .put("question", input.path("question").asText())
                        .put("name", file.data().path("name").asText())
                        .put("revision", file.revision());
        var chunks = scriptInput.putArray("chunks");
        for (int i = start; i < end; i++) chunks.add(entries.path(i).path("chunk"));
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
        var snapshot = store.snapshot(actor, id);
        // Keep overrides request-local all the way through model authorization and recall logging.
        if (input.has("retrieval") || input.has("queryProcessing")) {
            processing.validateQueryModel(actor,snapshot.base(),input);
            snapshot = new KnowledgeStore.Snapshot(snapshot.base().forTest(input, actor), snapshot.files());
        }
        if (input.has("documentIds") || input.has("folder")) {
            var ids = new HashSet<String>();
            for (var doc : input.path("documentIds")) ids.add(snapshot.doc(doc.asText()).id());
            String folder = input.path("folder").asText("");
            if (!folder.isEmpty()) for (String part : folder.split("/", -1)) segment(part);
            var matched = snapshot.files().stream()
                    .filter(file -> ids.isEmpty() || ids.contains(file.id()))
                    .filter(file -> folder.isEmpty() || folder.equals(file.data().path("folder").asText())
                            || file.data().path("folder").asText().startsWith(folder + "/"))
                    .toList();
            snapshot = new KnowledgeStore.Snapshot(snapshot.base(), matched);
        }
        String mode = input.path("mode").asText("auto");
        if ("auto".equals(mode)) mode = KnowledgePolicy.mode(snapshot.base().profile());
        String image = input.path("imageDataUrl").asText("");
        String query = image.isEmpty() ? required(input, "query", 500) : "";
        var settings = snapshot.base().profile().path("enrichment");
        String previous = settings.path("queryRewrite").asBoolean()
                && Set.of("context", "auto").contains(settings.at("/queryPolicy/rewrite").asText())
                ? input.path("previousQuestion").asText("") : "";
        return retrieve(actor.principal(), snapshot, "test", query, previous, image, mode, input.path("limit").asInt(KnowledgePolicy.topK(snapshot.base().profile(), 5)), start);
    }

    private ObjectNode retrieve(WorkspacePrincipal principal, KnowledgeStore.Snapshot snapshot,
            String source, String query, String previousQuestion, String image, String mode, int limit, long start) throws Exception {
        var input = JSON.createObjectNode().put("capture",true).put("query", query).put("imageDataUrl", image)
                .put("mode", mode).put("limit", limit);
        if (previousQuestion != null && !previousQuestion.isBlank())
            input.put("previousQuestion", previousQuestion.substring(0, Math.min(1024, previousQuestion.length())));
        ObjectNode result;
        JsonNode trace;
        try {
            var response = processing.read(principal, snapshot, "search", input);
            if (!(response instanceof ObjectNode data)) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
            trace = data.remove("_trace");
            result = validated(principal, snapshot, data, start);
        } catch (Exception failure) {
            records.record(principal,snapshot.base(),source,query,mode,limit,start,JSON.createObjectNode(),null,failure);
            throw failure;
        }
        records.record(principal,snapshot.base(),source,query,mode,limit,start,result,trace,null);
        return result;
    }

    private ObjectNode validated(WorkspacePrincipal principal, KnowledgeStore.Snapshot snapshot,
            JsonNode response, long start) throws Exception {
        if (!response.isObject()) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
        var result = ((ObjectNode) response).put("tookMs", (System.nanoTime() - start) / 1000000);
        checkResponse("searchResult", result);
        // Model calls may outlive a permission or configuration change.
        var current = snapshot;
        if (snapshot.base().profile().path("enabled").asBoolean()) {
            current = store.snapshot(store.actor(principal), snapshot.base().id());
            if (!current.base().profile().path("revision").equals(snapshot.base().profile().path("revision")))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        }
        for (var hit : result.path("hits")) {
            var doc = snapshot.doc(hit.path("documentId").asText());
            var live = current.doc(doc.id());
            ((ObjectNode) hit).put("chunkRevision", KnowledgeProcessing.chunkRevision(snapshot.base(), doc));
            if (!doc.version().equals(live.version()) || !KnowledgeProcessing.chunkRevision(snapshot.base(), doc)
                    .equals(KnowledgeProcessing.chunkRevision(current.base(), live)))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            if (!snapshot.base().id().equals(hit.path("baseId").asText())
                    || !doc.revision().equals(hit.path("revision").asText())
                    || hit.at("/chunk/index").asInt() >= KnowledgeProcessing.document(snapshot.base(), doc).path("chunkCount").asInt())
                throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
        }
        return result;
    }

    @Override
    public ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query)
            throws Exception {
        return search(principal, pins, query, "");
    }

    @Override
    public ArrayNode search(WorkspacePrincipal principal, JsonNode pins, String query, String previousQuestion)
            throws Exception {
        var result = JSON.createArrayNode();
        if (pins == null || pins.isMissingNode()) return result;
        check("bindings", pins);
        if (pins.isEmpty() || query == null || query.isBlank()) return result;
        String question = query.substring(0, Math.min(query.length(), 2048));
        var lists = new ArrayList<JsonNode>();
        int maxResults = 0;
        for (var snapshot : store.pinned(principal, pins)) {
            var profile = snapshot.base().profile();
            int topK = KnowledgePolicy.topK(profile, 6);
            maxResults = Math.max(maxResults, topK);
            lists.add(retrieve(principal, snapshot, "agent", question, previousQuestion, "", KnowledgePolicy.mode(profile),
                    topK, System.nanoTime()).path("hits"));
        }
        // Rerank and fusion scores are not calibrated across libraries. Merge by final position.
        var candidates = new ArrayList<JsonNode>();
        for (int rank = 0; rank < maxResults; rank++)
            for (var list : lists) if (list.has(rank)) candidates.add(list.get(rank));
        Set<String> seen = new HashSet<>();
        for (var candidate : candidates) {
            if (result.size() >= Math.min(12, maxResults)) break;
            var chunk = candidate.path("chunk");
            String passage = chunk.path("parentText").asText(chunk.path("text").asText());
            // Identical boilerplate or the same parent may surround two different figures.
            // Keep each distinct figure available to the Agent and its source locator.
            if (chunk.has("imageUrls")) passage += "\n" + chunk.path("imageUrls");
            if (!seen.add(passage)) continue;
            // Augmented terms can locate evidence, but they are never quoted as source material.
            ObjectNode evidence = candidate.deepCopy();
            ((ObjectNode) evidence.get("chunk")).remove(List.of("summary", "faq", "entities", "keywords", "times", "enrichmentError"));
            result.add(evidence);
        }
        return result;
    }
}
