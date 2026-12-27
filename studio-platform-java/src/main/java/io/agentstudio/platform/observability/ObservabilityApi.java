package io.agentstudio.platform.observability;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

import java.net.URI;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only telemetry for the actor's active workspace. Never accept a caller-supplied scope. */
public final class ObservabilityApi {
    private static final String PREFIX = "/api/observability/";
    private static final String ID = "(?!\\.{1,2}(?:/|$))[A-Za-z0-9_.:@-]{1,128}";
    private static final Pattern DETAIL = Pattern.compile("/v1/(?:runs|traces)/" + ID);
    private static final Pattern SIGNALS = Pattern.compile("/v1/traces/" + ID + "/signals");
    private static final Set<String> TRACE_FILTERS =
            Set.of(
                    "q",
                    "status",
                    "service",
                    "agent_id",
                    "missing_agent",
                    "model",
                    "has_anomalies",
                    "limit",
                    "offset");
    private final ObservabilityClient client;

    public ObservabilityApi(PlatformConfiguration config) {
        client =
                config.enabled("STUDIO_OBS_PROXY_ENABLED") ? new ObservabilityClient(config) : null;
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) {
        return read(exchange.getRequestMethod(), exchange.getRequestURI(), actor);
    }

    HttpApi.Result read(String method, URI request, Accounts.Actor actor) {
        if (!request.getPath().startsWith(PREFIX)) return null;
        if (!method.equals("GET")) throw fail(405, "OBSERVABILITY_READ_ONLY");
        var principal = actor.memberPrincipal();
        URI route = route(request);
        if (client == null) throw fail(503, "OBSERVABILITY_NOT_CONFIGURED");
        return HttpApi.ok(client.read(route, principal));
    }

    static URI route(URI request) {
        if (!request.getRawPath().startsWith(PREFIX)
                || request.isAbsolute()
                || request.getRawAuthority() != null
                || request.getRawFragment() != null) throw fail(400, "INVALID_OBSERVABILITY_ROUTE");
        String path = request.getPath().substring(PREFIX.length() - 1);
        Set<String> allowed =
                switch (path) {
                    case "/v1/agents" -> Set.of("q", "limit", "offset");
                    case "/v1/calls" -> Set.of(
                            "q", "status", "agent_id", "missing_agent", "has_anomalies", "limit", "offset");
                    case "/v1/traces" -> TRACE_FILTERS;
                    case "/v1/anomalies" -> Set.of("severity", "limit");
                    case "/v1/evaluations" -> Set.of("trace_id", "experiment_id", "limit");
                    case "/v1/pipeline/status",
                            "/v1/metrics/overview",
                            "/v1/config/otlp-snippets" ->
                            Set.of();
                    default -> {
                        if (SIGNALS.matcher(path).matches()) yield Set.of("after", "limit");
                        if (!DETAIL.matcher(path).matches())
                            throw fail(404, "OBSERVABILITY_ROUTE_NOT_FOUND");
                        yield Set.of();
                    }
                };
        // Rebuild a relative target from the allowlisted path. Preserve raw search encoding and
        // order.
        String query = request.getRawQuery();
        if (query == null || query.isEmpty()) return URI.create(path);
        if (query.length() > 4096 || !allowed.containsAll(HttpApi.query(query).keySet()))
            throw fail(400, "INVALID_OBSERVABILITY_QUERY");
        return URI.create(path + "?" + query);
    }
}
