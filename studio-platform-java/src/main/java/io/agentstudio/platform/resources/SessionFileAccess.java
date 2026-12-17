package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.validation.RequestFields;

import org.apache.pdfbox.Loader;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** File tools scoped to the gateway's authenticated turn. No client paths or remote URLs. */
public final class SessionFileAccess {
    public static final String PATH = "/internal/agent-session-files";
    private static final Map<String, String> MEDIA = Map.of("png", "image/png", "jpg", "image/jpeg",
            "jpeg", "image/jpeg", "webp", "image/webp", "gif", "image/gif", "pdf", "application/pdf");

    private SessionFileAccess() {}

    static JsonNode textArtifact(String name, String text) {
        if (name == null || !SessionFiles.textFile(name) || text == null
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text))
            throw fail(400, "INVALID_SESSION_FILE_TEXT");
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > 65536) throw fail(413, "SESSION_FILE_TOO_LARGE");
        return JSON.createObjectNode().put("name", name).put("size", data.length)
                .put("sha256", ContentDigests.sha256(data))
                .put("contentBase64", Base64.getEncoder().encodeToString(data));
    }

    static boolean visual(String name) {
        return MEDIA.containsKey(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
    }

    private static String uuid(JsonNode request, String field) {
        String value = request.path(field).textValue();
        if (value == null || !value.equals(RequestFields.uuid(value))) throw fail(400, "INVALID_IDENTIFIER");
        return value;
    }

    public static JsonNode execute(SessionFiles files, JsonNode request) throws Exception {
        return execute(files, request, null);
    }

    public static JsonNode executeManaged(SessionFiles files, JsonNode request) throws Exception {
        var key = ManagedTurn.Key.from(request);
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) request.deepCopy();
        body.remove(List.of("requestKey", "memberKey"));
        return execute(files, body, key);
    }

    private static JsonNode execute(SessionFiles files, JsonNode request, ManagedTurn.Key nativeKey)
            throws Exception {
        WorkspacePrincipal owner;
        try {
            owner = new WorkspacePrincipal(request.path("tenantId").asText(""), request.path("workspaceId").asText(""),
                    request.path("userId").asText(""));
        } catch (IllegalArgumentException invalid) {
            throw fail(400, "INVALID_SESSION_FILE_OWNER");
        }
        for (String key : List.of("tenantId", "workspaceId", "userId"))
            if (!request.path(key).isTextual()) throw fail(400, "INVALID_SESSION_FILE_OWNER");
        String session = request.path("officialRuntimeSessionId").textValue();
        String run = uuid(request, "runId"), operation = uuid(request, "operationId");
        var result = JSON.createObjectNode();
        switch (request.path("action").asText()) {
            case "read" -> {
                fields(request, "tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                        "runId", "operationId", "action", "id", "offset");
                String id = uuid(request, "id");
                var offset = request.path("offset");
                if (!offset.isMissingNode() && (!offset.isIntegralNumber() || !offset.canConvertToInt()
                        || offset.intValue() < 0)) throw fail(400, "INVALID_SESSION_FILE_OFFSET");
                for (var file : files.inputs(owner, session, run, nativeKey)) {
                    if (!id.equals(file.path("id").textValue())) continue;
                    if (!SessionFiles.textFile(file.path("name").textValue()))
                        throw fail(400, "SESSION_FILE_NOT_TEXT");
                    String text = SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(file));
                    int length = text.codePointCount(0, text.length());
                    int start = offset.asInt(0);
                    if (start > length) throw fail(400, "INVALID_SESSION_FILE_OFFSET");
                    int end = Math.min(length, start + 16384);
                    result.put("output", text.substring(text.offsetByCodePoints(0, start),
                            text.offsetByCodePoints(0, end)));
                    if (end < length) result.put("nextOffset", end);
                    result.putArray("artifacts");
                    return result;
                }
                throw fail(404, "SESSION_FILE_NOT_FOUND");
            }
            case "write" -> {
                fields(request, "tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                        "runId", "operationId", "action", "name", "text");
                String name = request.path("name").textValue(), text = request.path("text").textValue();
                var artifacts = JSON.createArrayNode().add(textArtifact(name, text));
                result.put("output", "Saved " + name);
                result.set("artifacts", files.save(owner, session, run, operation, artifacts, nativeKey));
                return result;
            }
            case "media" -> {
                fields(request, "tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                        "runId", "operationId", "action");
                var media = result.putArray("media");
                for (var file : files.inputs(owner, session, run, nativeKey)) {
                    String name = file.path("name").textValue();
                    String type = MEDIA.get(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
                    if (type == null) continue;
                    if (!matches(type, SkillWorkspaceFiles.bytes(file))) throw fail(400, "SESSION_FILE_MIME_MISMATCH");
                    media.addObject().put("name", name).put("mimeType", type)
                            .put("contentBase64", file.path("contentBase64").textValue());
                }
                return result;
            }
            default -> throw fail(400, "INVALID_SESSION_FILE_ACTION");
        }
    }

    private static boolean matches(String type, byte[] bytes) {
        try {
            if (type.equals("application/pdf")) {
                if (bytes.length < 8 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-"))
                    return false;
                try (var pdf = Loader.loadPDF(bytes)) {
                    return !pdf.isEncrypted() && pdf.getNumberOfPages() > 0;
                }
            }
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) return false;
                var reader = readers.next();
                try {
                    if (!type.equals(MEDIA.get(reader.getFormatName().toLowerCase(Locale.ROOT)))) return false;
                    reader.setInput(input, true, true);
                    int width = reader.getWidth(0), height = reader.getHeight(0);
                    return width > 0 && height > 0 && (long) width * height <= 20_000_000
                            && reader.read(0) != null;
                } finally {
                    reader.dispose();
                }
            }
        } catch (Exception invalid) {
            return false;
        }
    }
}
