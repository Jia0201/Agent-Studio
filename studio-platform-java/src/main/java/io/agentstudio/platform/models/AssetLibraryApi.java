package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Authenticated workbench routes only. No client-controlled storage keys or file locations. */
public final class AssetLibraryApi {
    private static final String ROOT = "/api/asset-library";
    private final AssetAnalysisService service;
    private final ModelAssets assets;

    public AssetLibraryApi(ModelConversations models, PlatformConfiguration config) {
        this.assets = models.getModelAssets();
        service = new AssetAnalysisService(models, config);
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.equals(ROOT) && !path.startsWith(ROOT + "/")) return null;
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        String route = path.substring(ROOT.length());
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        if ("POST".equals(x.getRequestMethod())) {
            if (!query.isEmpty()) throw fail(400, "INVALID_ASSET_QUERY");
            var body = HttpApi.body(x, 32768);
            return switch (route) {
                case "/delete" -> ok(service.delete(actor, body));
                case "/cancel" -> ok(service.cancel(actor, body));
                case "/analyses" -> new HttpApi.Result(202, service.submit(actor, body));
                default -> throw fail(404, "ASSET_ROUTE_NOT_FOUND");
            };
        }
        if (!"GET".equals(x.getRequestMethod())) throw fail(405, "METHOD_NOT_ALLOWED");
        if (route.isEmpty()) {
            String limit = query.getOrDefault("limit", DirectoryPageSize.DEFAULT_TEXT);
            if (!Set.of("cursor", "limit").containsAll(query.keySet()) || !limit.matches("[1-9][0-9]?|100"))
                throw fail(400, "INVALID_ASSET_QUERY");
            return ok(service.library.list(actor, Integer.parseInt(limit), query.get("cursor")));
        }
        String[] p = route.split("/", -1);
        if (p.length != 3 || !Set.of("analyses", "content").contains(p[2]))
            throw fail(404, "ASSET_ROUTE_NOT_FOUND");
        boolean content = p[2].equals("content");
        if (!Set.of("versionId", content ? "download" : "requestId").containsAll(query.keySet())
                || !query.containsKey("versionId") || !"1".equals(query.getOrDefault("download", "1")))
            throw fail(400, "INVALID_ASSET_QUERY");
        String id = RequestFields.uuid(p[1]);
        var metadata = assets.metadata(actor, id);
        if (!metadata.path("versionId").asText().equals(query.get("versionId")))
            throw fail(409, "ASSET_PIN_MISMATCH");
        var pin = ((ObjectNode) metadata.deepCopy()).retain("id","sessionId","versionId","revision","sha256");
        if (!content) return ok(service.lookup(actor, pin, query.get("requestId")));
        service.library.requireReady(actor, pin);
        long size = metadata.get("size").asLong(), start = 0, count = size;
        var headers = x.getResponseHeaders();
        headers.set("Accept-Ranges", "bytes");
        headers.set("X-Content-Type-Options", "nosniff");
        String range = x.getRequestHeaders().getFirst("Range");
        if (range != null) {
            try {
                long[] bounds = ArtifactApi.range(range, size);
                start = bounds[0];
                count = bounds[1] - start + 1;
                headers.set("Content-Range", "bytes " + start + "-" + bounds[1] + "/" + size);
            } catch (ConfigurationStore.Failure invalid) {
                headers.set("Content-Range", "bytes */" + size);
                throw invalid;
            }
        }
        var opened = assets.openRange(actor, id, start, count);
        try {
            if (!opened.metadata().get("versionId").equals(pin.get("versionId")))
                throw fail(409, "ASSET_PIN_MISMATCH");
            service.library.requireReady(actor, pin);
        } catch (Exception changed) {
            opened.close();
            throw changed;
        }
        headers.set("Content-Disposition", (query.containsKey("download") ? "attachment" : "inline")
                + "; filename*=UTF-8''" + URLEncoder.encode(metadata.get("name").asText(),
                        StandardCharsets.UTF_8).replace("+", "%20"));
        return new HttpApi.Result(range == null ? 200 : 206, new HttpApi.StreamBinary(
                opened.stream(), opened.metadata().get("mime").asText(), opened.length(), opened));
    }
}
