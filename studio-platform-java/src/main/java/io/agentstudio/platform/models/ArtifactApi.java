package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Authenticated private media upload/download boundary for the existing model playground. */
public final class ArtifactApi {
    final ModelAssets assets;

    public ArtifactApi(ModelAssets assets) {
        this.assets = assets;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (!path.equals("/api/artifacts") && !path.startsWith("/api/artifacts/")) return null;
        var q = HttpApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (path.equals("/api/artifacts") && method.equals("POST")) {
            if (!q.keySet().stream().allMatch(Set.of("sessionId", "retryId")::contains)
                    || !q.containsKey("sessionId")) throw fail(400, "ASSET_SESSION_REQUIRED");
            String session = RequestFields.uuid(q.get("sessionId"));
            assets.resources.db.read(
                    c -> {
                        assets.session(c, actor, session);
                        return null;
                    });
            try (var file = ModelMultipartUpload.read(x, assets.maxBytes)) {
                return new HttpApi.Result(
                        201,
                        assets.putFile(
                                actor,
                                session,
                                q.containsKey("retryId")
                                        ? RequestFields.uuid(q.get("retryId"))
                                        : null,
                                file.name,
                                file.mime,
                                file.path));
            }
        }
        String[] p = path.split("/");
        if (p.length < 4) throw fail(405, "METHOD_NOT_ALLOWED");
        String id = RequestFields.uuid(p[3]);
        if (p.length == 4 && method.equals("DELETE")) return HttpApi.ok(assets.delete(actor, id));
        if (p.length == 5 && method.equals("POST")) {
            if (p[4].equals("thumbnail")) return HttpApi.ok(assets.thumbnail(actor, id));
            if (p[4].equals("reconcile")) return HttpApi.ok(assets.reconcile(actor, id));
            if (p[4].equals("retry")) {
                if (assets.generated == null) throw fail(409, "ASSET_REUPLOAD_REQUIRED");
                return HttpApi.ok(assets.generated.retry(actor, id));
            }
        }
        if (p.length == 4 && method.equals("GET")) {
            if (!q.keySet().stream().allMatch(Set.of("download")::contains))
                throw fail(400, "INVALID_ASSET_QUERY");
            var metadata = assets.metadata(actor, id);
            long length = metadata.path("size").asLong(), offset = 0, count = length;
            String range = x.getRequestHeaders().getFirst("Range");
            int status = 200;
            x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            x.getResponseHeaders().set("Accept-Ranges", "bytes");
            x.getResponseHeaders()
                    .set(
                            "Content-Disposition",
                            ("1".equals(q.get("download")) ? "attachment" : "inline")
                                    + "; filename*=UTF-8''"
                                    + URLEncoder.encode(
                                                    metadata.path("name").asText(),
                                                    StandardCharsets.UTF_8)
                                            .replace("+", "%20"));
            if (range != null) {
                long[] bounds;
                try {
                    bounds = range(range, length);
                } catch (ConfigurationStore.Failure invalid) {
                    x.getResponseHeaders().set("Content-Range", "bytes */" + length);
                    throw invalid;
                }
                x.getResponseHeaders()
                        .set(
                                "Content-Range",
                                "bytes " + bounds[0] + "-" + bounds[1] + "/" + length);
                offset = bounds[0];
                count = bounds[1] - bounds[0] + 1;
                status = 206;
            }
            var opened = assets.openRange(actor, id, offset, count);
            return new HttpApi.Result(
                    status,
                    new HttpApi.StreamBinary(
                            opened.stream(),
                            opened.metadata().path("mime").asText(),
                            opened.length(),
                            opened));
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }

    static long[] range(String header, long length) {
        var matcher = Pattern.compile("bytes=([0-9]*)-([0-9]*)").matcher(header);
        if (!matcher.matches() || matcher.group(1).isEmpty() && matcher.group(2).isEmpty())
            throw fail(416, "INVALID_BYTE_RANGE");
        try {
            long first, last;
            if (matcher.group(1).isEmpty()) {
                long suffix = Long.parseLong(matcher.group(2));
                if (suffix <= 0) throw new NumberFormatException();
                first = Math.max(0, length - suffix);
                last = length - 1;
            } else {
                first = Long.parseLong(matcher.group(1));
                last =
                        matcher.group(2).isEmpty()
                                ? length - 1
                                : Math.min(length - 1, Long.parseLong(matcher.group(2)));
            }
            if (first < 0 || first >= length || last < first) throw new NumberFormatException();
            return new long[] {first, last};
        } catch (NumberFormatException e) {
            throw fail(416, "INVALID_BYTE_RANGE");
        }
    }
}
