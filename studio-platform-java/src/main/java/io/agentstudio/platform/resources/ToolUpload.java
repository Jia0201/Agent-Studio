package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/** In-memory multipart parts. Only the field name is part of the saved tool configuration. */
record ToolUpload(String name, String contentType, byte[] bytes) {
    static List<ToolUpload> forTest(JsonNode files) {
        if (files.isMissingNode()) return List.of();
        if (!files.isArray() || files.isEmpty() || files.size() > 8) throw fail(400, "INVALID_TOOL_FILES");
        for (var file : files) {
            String encoded = file.path("contentBase64").asText("");
            int padding = encoded.endsWith("==") ? 2 : encoded.endsWith("=") ? 1 : 0;
            if (encoded.length() / 4 * 3 - padding > SkillWorkspaceFiles.MAX_FILE)
                throw fail(413, "TOOL_FILES_TOO_LARGE");
        }
        try {
            var uploads = new ArrayList<ToolUpload>();
            for (var file : SessionFiles.validate(files)) uploads.add(part(file));
            return uploads;
        } catch (ConfigurationStore.Failure rejected) {
            if (rejected.status == 413) throw fail(413, "TOOL_FILES_TOO_LARGE");
            throw fail(400, "INVALID_TOOL_FILES");
        }
    }

    static List<ToolUpload> selected(JsonNode names, JsonNode turnInputs) {
        var available = new HashMap<String, JsonNode>();
        for (var file : turnInputs) available.put(file.get("name").textValue(), file);
        var uploads = new ArrayList<ToolUpload>();
        for (var name : names) {
            var file = available.remove(name.textValue());
            if (file == null) throw fail(400, "INVALID_TOOL_FILES");
            uploads.add(part(file));
        }
        return uploads;
    }

    private static ToolUpload part(JsonNode file) {
        String name = file.get("name").textValue();
        String type = switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "csv" -> "text/csv";
            case "tsv" -> "text/tab-separated-values";
            case "md" -> "text/markdown";
            case "json" -> "application/json";
            case "jsonl" -> "application/x-ndjson";
            case "xml" -> "application/xml";
            case "yaml", "yml" -> "application/yaml";
            case "txt", "log" -> "text/plain";
            default -> "application/octet-stream";
        };
        return new ToolUpload(name, type, Base64.getDecoder().decode(file.get("contentBase64").textValue()));
    }
}
