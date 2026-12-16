package io.agentstudio.platform.persistence.resource;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.resource.ResourceRows.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Whitelist only indexed fields. File bytes, credentials and debug payloads are not copied. */
public final class ResourceProjection {
    private ResourceProjection() {}

    public static List<Row> extract(String kind, JsonNode body) {
        var rows = new ArrayList<Row>();
        switch (kind) {
            case "skill-workspace" -> skill(rows, body, false);
            case "mcp-workspace", "mcp-workspace-publication" -> mcp(rows, body, false);
            case "agent-resource" -> {
                switch (body.path("type").asText()) {
                    case "skill" -> skill(rows, body, true);
                    case "mcp" -> mcp(rows, body, true);
                }
            }
            case "mcp-workspace-operation", "mcp-workspace-example", "mcp-workspace-candidate" ->
                    rows.add(operation(kind, body));
            case "mobile-home" -> mobileHome(rows, body);
            case "mobile-publication" -> {
                var pointer = new HomePublication();
                pointer.homeId = text(body, "homeId");
                pointer.pinnedVersionId = text(body, "versionIdPinned");
                pointer.pinnedRevision = number(body, "revisionPinned");
                rows.add(pointer);
            }
            case "experience" -> experience(rows, body);
            case "result-card", "application-template" -> rows.add(design(body));
        }
        return rows;
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).asText(null);
    }

    private static Long number(JsonNode node, String name) {
        if (!node.hasNonNull(name)) return null;
        try {
            long value = Long.parseLong(text(node, name));
            if (value >= 0) return value;
        } catch (NumberFormatException ignored) {
            // Reject malformed historical values without logging the source document.
        }
        throw new IllegalArgumentException("RESOURCE_DETAIL_NUMBER " + name);
    }

    private static Integer integer(JsonNode node, String name) {
        var value = number(node, name);
        return value == null ? null : Math.toIntExact(value);
    }

    private static Boolean flag(JsonNode node, String name) {
        if (!node.hasNonNull(name)) return null;
        if (!node.path(name).isBoolean())
            throw new IllegalArgumentException("RESOURCE_DETAIL_FLAG " + name);
        return node.path(name).booleanValue();
    }

    private static Long time(JsonNode node, String name) {
        return node.hasNonNull(name) ? Instant.parse(text(node, name)).toEpochMilli() : null;
    }

    private static void skill(List<Row> rows, JsonNode body, boolean release) {
        var data = release ? body.path("manifest") : body;
        var detail = new SkillDetail();
        detail.skillName = text(body, "name");
        detail.skillId = text(body, "skillId");
        detail.summaryText = text(data, "description");
        detail.executionMode = text(data, "executionMode");
        detail.entrypoint = text(data, "entrypoint");
        detail.pythonTarget = text(data, "pythonTarget");
        detail.policyVersionId = text(data, "policyVersionId");
        detail.storageFormat = text(data, "storageFormat");
        detail.packageHash = text(data, "packageHash");
        detail.contentDigest = text(data, release ? "workspaceContentDigest" : "contentDigest");
        detail.archiveHash = text(data, release ? "workspaceArchiveHash" : "archiveHash");
        if (release) {
            detail.skillType = "sandbox".equals(detail.executionMode) ? "script" : "instruction";
            detail.publishState = "published";
        } else {
            detail.skillType = text(data, "skillType");
            detail.baseRevision = number(body, "basePublishedRevision");
            detail.publishedRevision = number(body, "publishedRevision");
            detail.publishState =
                    detail.publishedRevision == null || detail.publishedRevision == 0
                            ? "draft"
                            : body.path("contentDigest").equals(body.path("lastPublishedDigest"))
                                    ? "published"
                                    : "modified";
        }
        rows.add(detail);
        int ordinal = 0;
        for (var file : data.path("files")) {
            var index = new SkillFile();
            index.ordinalNo = ordinal++;
            index.filePath = text(file, "path");
            index.contentDigest = text(file, "sha256");
            index.fileSize = integer(file, "size");
            index.isText = flag(file, "text");
            rows.add(index);
        }
    }

    private static void mcp(List<Row> rows, JsonNode body, boolean release) {
        var manifest = body.path("manifest");
        var config = release ? manifest.path("sourceConfiguration") : body.path("configuration");
        var auth = config.path("authentication");
        var link = config.path("connection");
        var publication = body.path("publication");
        var catalog = body.path("catalog");
        var check = body.path("connection");
        var detail = new McpDetail();
        detail.workspaceId = text(body, "workspaceId");
        detail.configName = release ? text(body, "name") : text(config, "name");
        detail.sourceType = config.path("sourceType").asText("remote_mcp");
        detail.transportType = link.path("transport").asText(text(manifest, "transport"));
        detail.serviceUrl = link.path("url").asText(text(manifest, "url"));
        detail.authType = text(auth, "type");
        detail.credentialId = text(auth.path("credentialRef"), "id");
        detail.credentialRevision = number(auth.path("credentialRef"), "revision");
        detail.configDigest =
                release
                        ? text(manifest, "configurationDigest")
                        : body.path("configurationDigest")
                                .asText(text(publication, "configurationDigest"));
        detail.catalogDigest =
                release ? text(manifest, "sourceCatalogHash") : text(catalog, "hash");
        detail.catalogConfigDigest = text(catalog, "configurationDigest");
        detail.publicationNo = number(publication, "version");
        detail.publishedResourceId = text(publication, "resourceId");
        detail.publishedRevision = number(publication, "resourceRevision");
        detail.publishState =
                release
                        ? "published"
                        : !publication.isObject()
                                ? "draft"
                                : publication
                                                .path("configurationDigest")
                                                .asText()
                                                .equals(detail.configDigest)
                                        ? "published"
                                        : "modified";
        detail.checkState = text(check, "status");
        detail.checkDigest = text(check, "configurationDigest");
        detail.checkTimeMs = time(check, "observedAt");
        detail.enabledCount = 0;
        rows.add(detail);
        // Older published remote MCP resources carry only an ordered allow list.
        boolean legacy = release && !config.isObject();
        int ordinal = 0;
        var mappings = new ArrayList<McpMapping>();
        for (var source : legacy ? manifest.path("allowedTools") : config.path("tools")) {
            var tool = new McpTool();
            tool.ordinalNo = ordinal++;
            tool.toolName = legacy ? source.asText() : text(source, "name");
            tool.isEnabled = legacy ? Boolean.TRUE : flag(source, "enabled");
            if (Boolean.TRUE.equals(tool.isEnabled)) detail.enabledCount++;
            tool.displayName = text(source, "title");
            tool.descriptionText = text(source, "description");
            tool.isInputDefined = source.hasNonNull("inputSchema");
            tool.isOutputDefined = source.hasNonNull("outputSchema");
            var request = source.path("request");
            tool.httpMethod = text(request, "method");
            tool.requestUrl = text(request, "url");
            tool.timeoutMs = integer(request, "timeoutMs");
            var toolAuth = source.path("authentication");
            tool.authType = text(toolAuth, "type");
            tool.credentialId = text(toolAuth.path("credentialRef"), "id");
            tool.credentialRevision = number(toolAuth.path("credentialRef"), "revision");
            rows.add(tool);
            mapFields(mappings, tool.toolName, source.path("mappings"), true);
            mapFields(mappings, tool.toolName, source.at("/response/fields"), false);
        }
        mappings.sort(
                Comparator.comparing((McpMapping m) -> m.toolName)
                        .thenComparing(m -> m.directionType)
                        .thenComparingInt(m -> m.ordinalNo));
        rows.addAll(mappings);
    }

    private static void mapFields(
            List<McpMapping> rows, String name, JsonNode fields, boolean input) {
        int ordinal = 0;
        for (var field : fields) {
            var row = new McpMapping();
            row.ordinalNo = ordinal++;
            row.toolName = name;
            row.directionType = input ? "input" : "output";
            row.sourcePointer = text(field, "from");
            row.targetLocation = input ? text(field, "in") : "field";
            row.targetName = text(field, input ? "target" : "name");
            rows.add(row);
        }
    }

    private static McpOperation operation(String kind, JsonNode body) {
        var row = new McpOperation();
        row.recordKind = kind;
        row.workspaceId = text(body, "workspaceId");
        row.operationId = text(body, "operationId");
        row.toolName = text(body, "tool");
        row.configRevision = number(body, "configurationRevision");
        row.configDigest = text(body, "configurationDigest");
        row.catalogDigest = text(body, "catalogHash");
        row.operationState = text(body, "state");
        row.dispatchState = text(body, "dispatchStatus");
        row.errorCode = text(body, "errorCode");
        row.startedMs = time(body, "startedAt");
        row.completedMs = time(body, "completedAt");
        row.applyMode = text(body, "applyMode");
        row.isApplicable = flag(body, "applicable");
        return row;
    }

    private static void mobileHome(List<Row> rows, JsonNode body) {
        var document = body.path("document");
        var home = new MobileHome();
        home.homeName = text(document, "name");
        home.templateKey = text(body, "builtinTemplateKey");
        home.applicationId = text(document, "applicationId");
        home.styleCode = text(document, "style");
        home.homeTitle = text(document, "title");
        home.summaryText = text(document, "description");
        home.inputPlaceholder = text(document, "inputPlaceholder");
        home.isHistoryVisible = flag(document, "showHistory");
        home.isAttachmentVisible = flag(document, "showAttachments");
        home.isVoiceVisible = flag(document, "showVoice");
        rows.add(home);
        int ordinal = 0;
        for (var question : document.path("questions")) {
            var item = new HomeQuestion();
            item.ordinalNo = ordinal++;
            item.questionText = question.asText();
            rows.add(item);
        }
    }

    private static void experience(List<Row> rows, JsonNode body) {
        var draft = body.path("draft");
        var publication = body.path("publication");
        var app = new ExperienceApp();
        app.appName = text(draft, "name");
        app.homeId = text(draft, "homeId");
        app.applicationId = text(draft, "applicationId");
        app.isEnabled = flag(body, "enabled");
        app.publicationNo = number(publication, "version");
        app.publicId = text(publication, "publicId");
        app.accessMode = text(publication, "accessMode");
        app.publishedHomeId = text(publication, "homeId");
        app.homeVersionId = text(publication, "homeVersionId");
        app.publishedApplicationId = text(publication, "applicationId");
        app.applicationVersionId = text(publication, "applicationVersionId");
        app.configRevision = number(publication, "configurationRevision");
        app.configDigest = text(publication, "configurationSha256");
        app.releaseId = text(publication, "releaseId");
        app.deploymentId = text(publication.path("presentation"), "deploymentId");
        app.publishedMs = time(publication, "publishedAt");
        rows.add(app);
        int ordinal = 0;
        for (var origin : publication.path("embedOrigins")) {
            var entry = new ExperienceOrigin();
            entry.ordinalNo = ordinal++;
            entry.originValue = origin.asText();
            rows.add(entry);
        }
    }

    private static DesignDocument design(JsonNode body) {
        var document = body.path("document");
        var row = new DesignDocument();
        row.documentKind = text(document, "kind");
        row.documentName = text(document, "name");
        row.summaryText = text(document, "description");
        row.cardId = text(document, "cardId");
        row.cardType = text(document, "type");
        row.toneCode = text(document, "tone");
        row.categoryCode = text(document, "category");
        row.templateGoal = text(document, "goal");
        row.publishedVersionId = text(body, "publishedVersionId");
        return row;
    }
}
