package io.agentstudio.platform.commons.logging;

import com.sun.net.httpserver.HttpExchange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Only allowlisted operation names. No raw paths, query, headers, body or exception messages. */
public final class RequestLog {
    private static final Logger ACCESS = LoggerFactory.getLogger("studio.access");
    private static final Logger ERROR = LoggerFactory.getLogger(RequestLog.class);
    private static final Set<String> ROUTES =
            Set.of(
                    "auth",
                    "login",
                    "captcha",
                    "me",
                    "permissions",
                    "runs",
                    "models",
                    "resources",
                    "agents",
                    "agent-applications",
                    "draft",
                    "studio",
                    "resource-entry",
                    "compile",
                    "agent-runs",
                    "agent-deployments",
                    "skill-workspaces",
                    "mcp-workspaces",
                    "external-agent-connections",
                    "experience",
                    "iam",
                    "roles",
                    "sessions",
                    "events",
                    "chats",
                    "workspaces",
                    "tenants",
                    "publications",
                    "model-playground",
                    "directory",
                    "skills",
                    "mcp",
                    "mobile",
                    "healthz",
                    "api",
                    "v2",
                    "internal",
                    "stream",
                    "agent-models");
    private final long slowMillis;
    private final String id = UUID.randomUUID().toString();
    private final String method, route;
    private final long received = System.nanoTime();
    private long started;

    private RequestLog(HttpExchange x, long slowMillis) {
        this.slowMillis = slowMillis;
        String verb = x.getRequestMethod();
        method =
                Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(verb)
                        ? verb
                        : "OTHER";
        route = route(x.getRequestURI().getPath());
        x.getResponseHeaders().set("X-Request-ID", id);
    }

    static String route(String path) {
        var out = new StringBuilder();
        for (String part : path.split("/", 10)) {
            if (!part.isEmpty()) out.append('/').append(ROUTES.contains(part) ? part : ":value");
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    public static RequestLog begin(HttpExchange x, long slowMillis) {
        return new RequestLog(x, slowMillis);
    }

    public String id() {
        return id;
    }

    public void dequeued() {
        started = System.nanoTime();
    }

    public static void error(Throwable e) {
        var frames = e.getStackTrace();
        ERROR.error(
                "platform_error type={} location={}",
                e.getClass().getSimpleName(),
                frames.length == 0 ? "unknown" : frames[0]);
    }

    public void failure(Throwable e) {
        ACCESS.warn("disconnected id={} type={}", id, e.getClass().getSimpleName());
    }

    public void finish(int status) {
        finish(status, null);
    }

    public void finish(int status, JdbcTiming database) {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - received);
        long queue = started == 0 ? elapsed : TimeUnit.NANOSECONDS.toMillis(started - received);
        var event =
                status >= 500
                        ? ACCESS.atError()
                        : elapsed >= slowMillis ? ACCESS.atWarn() : ACCESS.atInfo();
        event.addArgument(id)
                .addArgument(method)
                .addArgument(route)
                .addArgument(status)
                .addArgument(queue)
                .addArgument(elapsed)
                .addArgument(() -> database == null ? " dbScope=not_collected" : database.fields())
                .log("platform_request id={} method={} route={} status={} queueMs={} durationMs={}{}");
    }
}
