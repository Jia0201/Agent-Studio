package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import java.util.zip.*;

/** Bounded archive processing. Entries are never extracted or executed. */
final class SkillWorkspaceFiles {
    static final int MAX_FILES = 128, MAX_FILE = 1048576, MAX_TOTAL = 2097152, MAX_WIRE = 3200000;
    static final Map<String, Integer> LIMITS =
            Map.of(
                    "maxFiles",
                    MAX_FILES,
                    "maxFileBytes",
                    MAX_FILE,
                    "maxTotalBytes",
                    MAX_TOTAL,
                    "maxImportBytes",
                    MAX_WIRE,
                    "maxDefinitionBytes",
                    SkillRuntimeFiles.MAX_DEFINITION_BYTES);

    static byte[] bytes(JsonNode file) {
        if (!file.path("contentBase64").isTextual()
                || file.path("contentBase64").asText().length() > 1400000)
            throw fail(400, "SKILL_FILE_INVALID");
        String b = file.path("contentBase64").asText();
        try {
            byte[] out = Base64.getDecoder().decode(b);
            if (out.length > MAX_FILE || !Base64.getEncoder().encodeToString(out).equals(b))
                throw new IllegalArgumentException();
            return out;
        } catch (IllegalArgumentException e) {
            throw fail(400, "SKILL_FILE_INVALID");
        }
    }

    static String text(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw fail(400, "SKILL_TEXT_ENCODING_INVALID");
        }
    }

    static ObjectNode file(String path, byte[] data) throws Exception {
        SkillPackagesApi.path(path);
        if (data.length > MAX_FILE) throw fail(413, "SKILL_FILE_TOO_LARGE");
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("path", path)
                .put("sha256", SkillPackagesApi.digest(data))
                .put("contentBase64", Base64.getEncoder().encodeToString(data))
                .put("size", data.length);
    }

    static ArrayNode normalize(JsonNode files) throws Exception {
        if (!files.isArray() || files.size() > MAX_FILES)
            throw fail(400, "SKILL_FILE_COUNT_INVALID");
        var sorted = new TreeMap<String, JsonNode>();
        long total = 0;
        for (var f : files) {
            fields(f, "path", "contentBase64", "sha256", "size");
            String path = required(f, "path", 240);
            SkillPackagesApi.path(path);
            if (!path.equals(f.path("path").asText())) throw fail(400, "SKILL_PATH_INVALID");
            byte[] bytes = bytes(f);
            var normalized = file(path, bytes);
            if (f.has("sha256") && !f.path("sha256").equals(normalized.path("sha256")))
                throw fail(400, "SKILL_FILE_HASH_MISMATCH");
            if (sorted.put(path, normalized) != null) throw fail(400, "SKILL_PATH_DUPLICATE");
            total += bytes.length;
            if (total > MAX_TOTAL) throw fail(413, "SKILL_PACKAGE_TOO_LARGE");
        }
        for (String path : sorted.keySet()) {
            int slash = path.indexOf('/');
            while (slash >= 0) {
                if (sorted.containsKey(path.substring(0, slash)))
                    throw fail(400, "SKILL_PATH_CONFLICT");
                slash = path.indexOf('/', slash + 1);
            }
        }
        var out = ConfigurationStore.JSON.createArrayNode();
        sorted.values().forEach(out::add);
        return out;
    }

    static JsonNode index(JsonNode files) {
        var index = ConfigurationStore.JSON.createArrayNode();
        for (var f : files) {
            var item = (ObjectNode) f.deepCopy();
            item.remove("contentBase64");
            String p = f.path("path").asText();
            item.put(
                    "text",
                    p.matches("(?i).+\\.(md|py|txt|json|yaml|yml|csv|toml|xml|html|css|js|ts)$"));
            index.add(item);
        }
        return index;
    }

    static ArrayNode parse(String format, String base64) throws Exception {
        if (base64 == null || base64.length() > 4300000) throw fail(413, "SKILL_IMPORT_TOO_LARGE");
        byte[] data;
        try {
            data = Base64.getDecoder().decode(base64);
            if (!Base64.getEncoder().encodeToString(data).equals(base64))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw fail(400, "SKILL_IMPORT_INVALID");
        }
        if (data.length > MAX_WIRE) throw fail(413, "SKILL_IMPORT_TOO_LARGE");
        if (format.equals("json")) {
            JsonNode input;
            try {
                input = ConfigurationStore.JSON.readTree(data);
            } catch (Exception e) {
                throw fail(400, "SKILL_IMPORT_INVALID");
            }
            var files = normalize(input.isArray() ? input : input.path("files"));
            if (input.has("packageHash")
                    && !SkillPackagesApi.packageHash(files)
                            .equals(input.path("packageHash").asText()))
                throw fail(400, "SKILL_PACKAGE_HASH_MISMATCH");
            if (input.has("instructions")) {
                boolean matched = false;
                for (var f : files)
                    if (f.path("path").asText().equals("SKILL.md"))
                        matched =
                                input.path("instructions").isTextual()
                                        && Arrays.equals(
                                                input.path("instructions")
                                                        .asText()
                                                        .getBytes(StandardCharsets.UTF_8),
                                                bytes(f));
                if (!matched) throw fail(400, "SKILL_INSTRUCTIONS_MISMATCH");
            }
            return files;
        }
        if (!format.equals("zip")) throw fail(400, "SKILL_IMPORT_FORMAT_UNSUPPORTED");
        return zip(data);
    }

    static int u16(byte[] b, int p) {
        return (b[p] & 255) | ((b[p + 1] & 255) << 8);
    }

    static long u32(byte[] b, int p) {
        return Integer.toUnsignedLong(
                (b[p] & 255)
                        | ((b[p + 1] & 255) << 8)
                        | ((b[p + 2] & 255) << 16)
                        | ((b[p + 3] & 255) << 24));
    }

    static ArrayNode zip(byte[] data) throws Exception {
        int end = -1;
        for (int i = data.length - 22; i >= Math.max(0, data.length - 65557); i--)
            if (u32(data, i) == 0x06054b50L && i + 22 + u16(data, i + 20) == data.length) {
                end = i;
                break;
            }
        if (end < 0
                || u16(data, end + 4) != 0
                || u16(data, end + 6) != 0
                || u16(data, end + 8) != u16(data, end + 10)) throw fail(400, "SKILL_ZIP_INVALID");
        int count = u16(data, end + 10);
        long offset = u32(data, end + 16), length = u32(data, end + 12);
        if (count > 256 || offset + length != end || offset > data.length)
            throw fail(400, "SKILL_ZIP_INVALID");
        var expected = new LinkedHashMap<String, Long>();
        int p = (int) offset;
        long total = 0;
        for (int i = 0; i < count; i++) {
            if (p + 46 > end || u32(data, p) != 0x02014b50L) throw fail(400, "SKILL_ZIP_INVALID");
            int flags = u16(data, p + 8),
                    method = u16(data, p + 10),
                    n = u16(data, p + 28),
                    extra = u16(data, p + 30),
                    comment = u16(data, p + 32);
            long size = u32(data, p + 24), external = u32(data, p + 38);
            if ((flags & 1) != 0
                    || !Set.of(0, 8).contains(method)
                    || p + 46 + n + extra + comment > end
                    || u16(data, p + 34) != 0) throw fail(400, "SKILL_ZIP_UNSUPPORTED");
            int mode = (int) (external >>> 16) & 0170000;
            if (mode != 0 && mode != 0100000 && mode != 0040000)
                throw fail(400, "SKILL_ZIP_LINK_FORBIDDEN");
            String name = text(Arrays.copyOfRange(data, p + 46, p + 46 + n));
            boolean directory = name.endsWith("/");
            SkillPackagesApi.path(directory ? name.substring(0, name.length() - 1) : name);
            if (directory && size != 0 || mode == 0040000 && !directory)
                throw fail(400, "SKILL_ZIP_INVALID");
            if (expected.put(name, size) != null) throw fail(400, "SKILL_PATH_DUPLICATE");
            if (!directory) {
                total += size;
                if (size > MAX_FILE || total > MAX_TOTAL)
                    throw fail(413, "SKILL_PACKAGE_TOO_LARGE");
            }
            p += 46 + n + extra + comment;
        }
        if (p != end) throw fail(400, "SKILL_ZIP_INVALID");
        var files = ConfigurationStore.JSON.createArrayNode();
        var seen = new HashSet<String>();
        long decoded = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (!expected.containsKey(name) || !seen.add(name))
                    throw fail(400, "SKILL_ZIP_INVALID");
                byte[] bytes = zip.readNBytes(MAX_FILE + 1);
                decoded += bytes.length;
                if (bytes.length != expected.get(name)
                        || bytes.length > MAX_FILE
                        || decoded > MAX_TOTAL) throw fail(413, "SKILL_PACKAGE_TOO_LARGE");
                if (!entry.isDirectory()) files.add(file(name, bytes));
                zip.closeEntry();
            }
        } catch (ConfigurationStore.Failure e) {
            throw e;
        } catch (IOException e) {
            throw fail(400, "SKILL_ZIP_INVALID");
        }
        if (seen.size() != expected.size()) throw fail(400, "SKILL_ZIP_INVALID");
        return normalize(files);
    }

    static ArrayNode merge(JsonNode current, JsonNode incoming, JsonNode decisions)
            throws Exception {
        var choices = new HashMap<String, JsonNode>();
        if (!decisions.isArray()) throw fail(400, "SKILL_IMPORT_DECISIONS_REQUIRED");
        for (var d : decisions) {
            fields(d, "path", "action", "targetPath");
            String path = required(d, "path", 240);
            if (choices.put(path, d) != null
                    || !Set.of("replace", "rename", "skip").contains(d.path("action").asText()))
                throw fail(400, "SKILL_IMPORT_DECISION_INVALID");
        }
        var out = new TreeMap<String, JsonNode>();
        current.forEach(f -> out.put(f.path("path").asText(), f));
        var incomingPaths = new HashSet<String>();
        for (var f : incoming) {
            String path = f.path("path").asText();
            incomingPaths.add(path);
            var d = choices.get(path);
            if (out.containsKey(path) && d == null)
                throw fail(409, "SKILL_IMPORT_CONFLICT_REQUIRES_DECISION");
            String action = d == null ? "add" : d.path("action").asText();
            if (action.equals("skip")) continue;
            String target = action.equals("rename") ? required(d, "targetPath", 240) : path;
            SkillPackagesApi.path(target);
            if (action.equals("rename") && (target.equals(path) || out.containsKey(target)))
                throw fail(409, "SKILL_IMPORT_RENAME_CONFLICT");
            var copy = (ObjectNode) f.deepCopy();
            copy.put("path", target);
            out.put(target, copy);
        }
        if (!incomingPaths.containsAll(choices.keySet()))
            throw fail(400, "SKILL_IMPORT_DECISION_INVALID");
        var files = ConfigurationStore.JSON.createArrayNode();
        out.values().forEach(files::add);
        return normalize(files);
    }
}
