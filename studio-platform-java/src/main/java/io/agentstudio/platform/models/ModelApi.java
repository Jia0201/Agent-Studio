package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Routes for legacy model playground pages, backed by the Java model domain. */
public final class ModelApi implements AutoCloseable {
    public final ModelConversations models;
    final Accounts accounts;

    public ModelApi(Resources resources, Accounts accounts) {
        this(resources, accounts, StudioExecutors.defaults());
    }

    public ModelApi(Resources resources, Accounts accounts, StudioExecutors pools) {
        this.models = new ModelConversations(resources, 5000, 86400000, pools);
        this.accounts = accounts;
    }

    public static boolean owns(String path) {
        return path.equals("/usage")
                || path.equals("/usage/export")
                || path.equals("/runs")
                || path.startsWith("/runs/")
                || path.equals("/conversations")
                || path.startsWith("/conversations/")
                || path.equals("/experiments")
                || path.equals("/decision/run")
                || path.equals("/asset-sessions")
                || path.startsWith("/asset-sessions/");
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath().substring(4), method = x.getRequestMethod();
        String[] p = path.split("/");
        if ((path.equals("/usage") || path.equals("/usage/export")) && method.equals("GET")) {
            var report =
                    ModelUsage.report(models, a, HttpApi.query(x.getRequestURI().getRawQuery()));
            return HttpApi.ok(
                    path.endsWith("/export")
                            ? new HttpApi.Binary(
                                    ModelUsage.csv(report).getBytes(StandardCharsets.UTF_8),
                                    "text/csv; charset=utf-8")
                            : report);
        }
        if (path.equals("/runs") && method.equals("POST"))
            return new HttpApi.Result(202, models.submit(a, HttpApi.body(x)));
        if (p.length >= 3 && p[1].equals("runs")) {
            String id = p[2];
            if (p.length == 3 && method.equals("GET")) return HttpApi.ok(models.get(a, id));
            if (p.length == 4 && p[3].equals("cancel") && method.equals("POST"))
                return HttpApi.ok(models.cancel(a, id));
            if (p.length == 4 && p[3].equals("retry") && method.equals("POST"))
                return HttpApi.ok(models.retry(a, id));
            if (p.length == 4 && p[3].equals("reconcile") && method.equals("POST"))
                return HttpApi.ok(models.asyncRuns.reconcile(a, id, HttpApi.body(x)));
        }
        if (path.equals("/conversations") && method.equals("GET"))
            return HttpApi.ok(models.conversations(a, HttpApi.query(x.getRequestURI().getRawQuery())));
        if (p.length == 3 && p[1].equals("conversations") && method.equals("GET"))
            return HttpApi.ok(models.conversation(a, p[2]));
        if (path.equals("/experiments")) {
            if (method.equals("GET")) return HttpApi.ok(models.experiments(a));
            if (method.equals("POST"))
                return new HttpApi.Result(201, models.experiment(a, HttpApi.body(x)));
        }
        if (path.equals("/decision/run") && method.equals("POST")) {
            accounts.rate("decision-run:" + a.userId(), 30);
            return HttpApi.ok(new DecisionService(models.resources).run(a, HttpApi.body(x)));
        }
        if (path.equals("/asset-sessions") && method.equals("POST"))
            return new HttpApi.Result(201, models.assetSession(a, HttpApi.body(x)));
        if (p.length == 4
                && p[1].equals("asset-sessions")
                && p[3].equals("assets")
                && method.equals("GET"))
            return HttpApi.ok(
                    models.assets(
                            a, p[2], HttpApi.query(x.getRequestURI().getRawQuery()).get("date")));
        throw fail(404, "MODEL_ROUTE_NOT_FOUND");
    }

    public void events(HttpExchange x, Accounts.Actor a, String id) throws Exception {
        var initial = models.get(a, id);
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        long after = cursor(query.getOrDefault("after", "0"));
        String last = x.getRequestHeaders().getFirst("Last-Event-ID");
        if (last != null) after = Math.max(after, cursor(last));
        var signal = models.subscribe(id);
        try {
            x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            x.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            x.getResponseHeaders().set("X-Accel-Buffering", "no");
            x.sendResponseHeaders(200, 0);
            long lastAuthentication = 0;
            boolean terminal = !ModelConversations.ACTIVE.contains(initial.path("status").asText());
            try (var out = x.getResponseBody()) {
                while (!models.closed) {
                    long generation = signal.generation;
                    if (System.currentTimeMillis() - lastAuthentication >= 15000) {
                        var actor = accounts.authenticate(HttpApi.cookie(x, "studio_session"));
                        if (actor == null
                                || !actor.userId().equals(a.userId())
                                || !actor.spaceId().equals(a.spaceId())
                                || !actor.tenantId().equals(a.tenantId())) break;
                        lastAuthentication = System.currentTimeMillis();
                    }
                    var batch = models.events(a, id, after);
                    for (var e : batch) {
                        after = e.path("id").asLong();
                        String type = e.path("type").asText();
                        if (Set.of(
                                        "succeeded",
                                        "failed",
                                        "cancelled",
                                        "submitting_unknown",
                                        "interrupted")
                                .contains(type)) terminal = true;
                        else if (Set.of(
                                        "queued",
                                        "submitting",
                                        "submitted",
                                        "running",
                                        "cancel_requested",
                                        "output")
                                .contains(type)) terminal = false;
                        out.write(
                                ("id: " + after + "\ndata: " + json(e) + "\n\n")
                                        .getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                    if (batch.size() == 500) continue;
                    if (terminal) break;
                    synchronized (signal) {
                        if (generation == signal.generation) signal.wait(15000);
                    }
                    out.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (java.io.IOException ignored) {
                /* Client disconnect does not cancel the provider request. */
            }
        } finally {
            models.unsubscribe(id, signal);
            x.close();
        }
    }

    public static long cursor(String value) {
        try {
            long n = Long.parseLong(value);
            if (n < 0) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            throw fail(400, "INVALID_EVENT_CURSOR");
        }
    }

    public void close() {
        models.close();
    }
}
