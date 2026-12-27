package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.validation.DraftMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Only named text-file replacements and a small metadata whitelist can become a candidate. */
public final class SkillBuilderProposal {
    private static final int LIMIT = 32_768;
    private static final Pattern TEXT =
            Pattern.compile("(?i).+\\.(md|txt|json|csv|ya?ml|toml|xml|py)$");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|\\b(?:sk-|gh[pousr]_)[a-z0-9_-]{16,}"
                    + "|\\bbearer\\s+[a-z0-9._~+/-]{12,}"
                    + "|(?:api[-_ ]?key|access[-_ ]?token|client[-_ ]?secret|password|密码|密钥)"
                    + "[\"']?\\s*[=:：]\\s*[\"']?[^\\s\"',}{]{6,}");
    private final ObjectNode base;
    private final Set<String> protectedFiles = new HashSet<>();
    private final String context;

    public static SkillBuilderProposal prepare(JsonNode body, ObjectNode source) throws Exception {
        ObjectNode base = source == null ? JSON.createObjectNode() : source.deepCopy();
        if (body.has("draft")) {
            var draft = SkillWorkspaceApi.document(body.get("draft"));
            var files = files(base);
            files.putAll(files(draft));
            base.setAll(draft);
            base.set("files", JSON.valueToTree(files.values()));
            base = SkillWorkspaceApi.document(base);
        }
        return new SkillBuilderProposal(body, base);
    }

    private static Map<String, JsonNode> files(ObjectNode base) {
        var files = new TreeMap<String, JsonNode>();
        for (var file : base.path("files")) files.put(file.path("path").asText(), file);
        return files;
    }

    private SkillBuilderProposal(JsonNode body, ObjectNode base) {
        this.base = base;
        var ctx = JSON.createObjectNode();
        String input = safe(body.path("input").asText());
        ctx.put("input", input);
        int total = 0;
        var materials = ctx.putArray("materials");
        for (var file : body.path("materials")) {
            String name = safe(file.path("name").asText());
            String content = safe(file.path("content").asText());
            if (name.isBlank() || content.isBlank()) throw fail(400, "INVALID_SKILL_BUILDER_REQUEST");
            total += content.codePointCount(0, content.length());
            if (total > 24_000) throw fail(400, "SKILL_BUILDER_MATERIAL_LIMIT");
            materials.add(file);
        }
        // A retained chat already owns its previous turns. Do not mix in browser-provided history.
        var prior = body.has("conversationId") ? JSON.createArrayNode() : body.path("history");
        for (var turn : prior) {
            safe(turn.path("input").asText());
            safe(turn.path("reply").asText());
        }
        var draft = ctx.putObject("draft");
        for (String field : List.of("name", "description"))
            if (base.has(field)) draft.put(field, safe(base.path(field).asText()));
        var entries = draft.putArray("files");
        var requested = new LinkedHashMap<String, ObjectNode>();
        var optional = new LinkedHashMap<String, ObjectNode>();
        for (var file : base.path("files")) {
            String path = safe(file.path("path").asText());
            var entry = entries.addObject().put("path", path);
            if (path.equals("SKILL.md")) {
                entry.put("content", safe(SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(file))));
            } else {
                protectedFiles.add(path);
                if (TEXT.matcher(path).matches() && file.path("size").asLong() <= 3L * LIMIT) {
                    var group = input.contains(path) ? requested : optional;
                    group.put(path, entry);
                }
            }
        }
        // Keep the root, explicit file targets and recent exchanges ahead of unrelated text.
        // Charge the actual JSON escaping without re-serializing the entire package for each file.
        var history = JSON.createArrayNode();
        if (!prior.isEmpty()) ctx.set("history", history);
        int remaining = LIMIT - ctx.toString().length();
        if (remaining < 0) throw fail(400, "BUILDER_CONTEXT_TOO_LARGE");
        var originals = files(base);
        remaining = includeText(requested, originals, remaining);
        for (int i = prior.size() - 1; i >= 0; i--) {
            var turn = prior.get(i);
            int length = turn.toString().length() + (history.isEmpty() ? 0 : 1);
            if (length > remaining) break;
            history.insert(0, turn);
            remaining -= length;
        }
        includeText(optional, originals, remaining);
        this.context = ctx.toString();
    }

    // Binary, sensitive and oversized attachments stay intact outside the model context.
    private int includeText(Map<String, ObjectNode> entries, Map<String, JsonNode> originals, int remaining) {
        for (var item : entries.entrySet()) {
            String content;
            try {
                content = SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(originals.get(item.getKey())));
            } catch (Failure invalid) {
                if (!"SKILL_TEXT_ENCODING_INVALID".equals(invalid.getMessage())) throw invalid;
                continue;
            }
            if (content.indexOf('\0') >= 0 || SENSITIVE.matcher(content).find()) continue;
            var entry = item.getValue();
            int before = entry.toString().length();
            int length = entry.put("content", content).toString().length() - before;
            if (length > remaining) {
                entry.remove("content");
                continue;
            }
            remaining -= length;
            protectedFiles.remove(item.getKey());
        }
        return remaining;
    }

    public String context() {
        return context;
    }

    /** Never stream a suffix that could still become a credential in a later delta.
     * The full, validated reply in the receipt accounts for any ambiguous trailing text. */
    public static Consumer<String> safePreview(Consumer<String> sink) {
        return safePreview(sink, 8000);
    }

    static Consumer<String> safePreview(Consumer<String> sink, int limit) {
        if (sink == null) return null;
        return new Consumer<>() {
            private final StringBuilder text = new StringBuilder();
            private int released;
            private boolean suppressed;

            @Override public void accept(String part) {
                if (suppressed) return;
                if (part.length() > limit - text.length() || part.indexOf('\0') >= 0
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(part)) {
                    suppressed = true;
                    return;
                }
                text.append(part);
                var match = SENSITIVE.matcher(text).useTransparentBounds(true);
                int end = released;
                while (end < text.length()) {
                    if (match.region(end, text.length()).lookingAt()) {
                        suppressed = true;
                        return;
                    }
                    if (match.hitEnd()) break;
                    end += Character.charCount(text.codePointAt(end));
                }
                if (end > released) sink.accept(text.substring(released, end));
                released = end;
            }
        };
    }

    static String safe(String text) {
        if (text.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text))
            throw fail(400, "INVALID_SKILL_BUILDER_REQUEST");
        if (SENSITIVE.matcher(text).find()) throw fail(400, "SKILL_BUILDER_SENSITIVE_CONTENT");
        return text;
    }

    private static Failure invalid() {
        return fail(502, "SKILL_BUILDER_INVALID_PROPOSAL");
    }

    ObjectNode answer(String output, String key) throws Exception {
        return answer(output, key, null);
    }

    public ObjectNode answer(String output, String key, ArrayNode exports) throws Exception {
        if (output == null || output.length() > 65_536) throw invalid();
        String raw = output.strip();
        if (raw.startsWith("```") && raw.endsWith("```") && raw.length() >= 6)
            raw = raw.substring(3, raw.length() - 3).replaceFirst("(?i)^json\\s*", "").strip();
        try {
            JsonNode plan = JSON.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(raw);
            if (plan == null) throw invalid();
            if (exports == null) fields(plan, "reply", "changes");
            else fields(plan, "reply", "changes", "downloads");
            var answer = JSON.createObjectNode().put("requestKey", key)
                    .put("reply", safe(required(plan, "reply", 4000)));
            JsonNode changes = plan.path("changes");
            fields(changes, "name", "description", "files", "skillType");
            // A legacy response may carry a category. It never selects files or grants execution.
            if (changes.has("skillType")) {
                if (!Set.of("instruction", "script").contains(changes.path("skillType").asText()))
                    throw invalid();
                ((ObjectNode) changes).remove("skillType");
            }
            if (!changes.isEmpty()) answer.set("document", apply(changes));
            if (exports != null && plan.has("downloads")) {
                var downloads = plan.get("downloads");
                if (!downloads.isArray() || downloads.size() > 8) throw invalid();
                var names = new HashSet<String>();
                for (var item : downloads) {
                    fields(item, "name", "text");
                    String name = safe(required(item, "name", 256));
                    if (!name.equals(item.get("name").textValue())
                            || !names.add(name.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT))) throw invalid();
                    exports.add(SessionFileAccess.textArtifact(name, safe(secret(item, "text", 65_536))));
                }
            }
            return answer;
        } catch (Failure | IOException ignored) {
            // Never propagate model output, field names or parser excerpts.
            throw invalid();
        }
    }

    /** The server compares validated files, never trusts a model-supplied risk or permission flag. */
    public void review(ObjectNode reply, String mode) throws Exception {
        reply.put("mode", mode);
        if (!(reply.get("document") instanceof ObjectNode candidate)) {
            reply.put("state", "answered");
            return;
        }
        var prior = files(base);
        var accepted = files(base);
        boolean changed = !candidate.path("name").equals(base.path("name"))
                || !candidate.path("description").equals(base.path("description"));
        boolean pending = false;
        for (var file : candidate.path("files")) {
            String path = file.path("path").asText();
            if (prior.containsKey(path)
                    && prior.get(path).path("contentBase64").equals(file.path("contentBase64"))) continue;
            if (DraftMode.requiresConfirmation(mode, path.toLowerCase(Locale.ROOT).endsWith(".py"))) {
                pending = true;
            } else {
                accepted.put(path, file);
                changed = true;
            }
        }
        boolean all = DraftMode.requiresConfirmation(mode, false);
        if (pending || all && changed) {
            reply.put("state", "pending");
            reply.set("pendingDocument", reply.remove("document"));
            if (!all && changed) {
                var ordinary = candidate.deepCopy();
                ordinary.set("files", JSON.valueToTree(accepted.values()));
                reply.set("document", SkillWorkspaceApi.document(ordinary));
            }
        } else if (changed) {
            reply.put("state", "applied");
        } else {
            reply.remove("document");
            reply.put("state", "answered");
        }
    }

    public int fileCount() { return base.path("files").size(); }

    void checkPath(String path, Set<String> touched) {
        if (!path.equals(path.strip()) || path.length() > 240 || !TEXT.matcher(path).matches()
                || !touched.add(path) || protectedFiles.contains(path)) throw invalid();
        SkillRuntimeFiles.path(path);
    }

    private ObjectNode apply(JsonNode changes) throws Exception {
        var next = base.deepCopy();
        next.remove("skillType");
        for (String field : List.of("name", "description"))
            if (changes.has(field)) next.put(field, safe(required(changes, field, 500)));
        var files = files(base);
        var touched = new HashSet<String>();
        if (changes.has("files") && !changes.path("files").isArray()) throw invalid();
        for (var file : changes.path("files")) {
            fields(file, "path", "content");
            String path = safe(required(file, "path", 240));
            if (!path.equals(file.path("path").asText())) throw invalid();
            checkPath(path, touched);
            String content = safe(secret(file, "content", 50_000));
            if (content.isBlank()) throw invalid();
            files.put(path, SkillWorkspaceFiles.file(path, content.getBytes(StandardCharsets.UTF_8)));
        }
        if (!files.containsKey("SKILL.md")
                || SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(files.get("SKILL.md"))).isBlank())
            throw invalid();
        next.set("files", JSON.valueToTree(files.values()));
        return SkillWorkspaceApi.document(next);
    }
}
