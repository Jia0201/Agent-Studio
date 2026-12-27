package io.agentstudio.platform.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;

import io.agentstudio.platform.channels.ExternalAgentApi;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.RequestLog;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.knowledge.KnowledgeClient;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.InternalToolAccess;
import io.agentstudio.platform.resources.SessionFileAccess;
import io.agentstudio.platform.transport.HttpApi;

import org.slf4j.MDC;

import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.util.function.Predicate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Independently executable platform API. No model execution or ReAct implementation. */
public final class PlatformServer implements AutoCloseable {
    private static final String ACCESS_DENIED = "当前账号没有操作权限，请联系管理员确认授权。";
    private static final String RATE_LIMITED = "请求过于频繁，请稍后重试";
    private static final String SERVICE_UNAVAILABLE = "服务暂时不可用，请稍后再试～";

    private final HttpServer server;
    private final Predicate<InetAddress> trustedIngress;
    private final long slowRequestMillis;
    private final ExecutorService transport, executor, streams, callbackPool;
    private final ScheduledExecutorService streamChecks;
    private final ConfigurationStore store;
    private final Map<String, WorkspacePrincipal> principals;
    private final ExecutionLinks execution;
    private final WorkbenchApi workbench;
    private final IngressPolicy ingress = new IngressPolicy();

    public PlatformServer(
            int port, ConfigurationStore store, Map<String, WorkspacePrincipal> principals)
            throws Exception {
        this(port, store, principals, null);
    }

    public PlatformServer(
            int port,
            ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals,
            ExecutionLinks execution)
            throws Exception {
        this(port, store, principals, execution, null);
    }

    public PlatformServer(
            int port,
            ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals,
            ExecutionLinks execution,
            WorkbenchApi workbench)
            throws Exception {
        this("127.0.0.1", port, store, principals, execution, workbench);
    }

    public PlatformServer(
            String address,
            int port,
            ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals,
            ExecutionLinks execution,
            WorkbenchApi workbench)
            throws Exception {
        this(address, port, store, principals, execution, workbench, StudioExecutors.defaults());
    }

    public PlatformServer(
            String address,
            int port,
            ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals,
            ExecutionLinks execution,
            WorkbenchApi workbench,
            StudioExecutors pools)
            throws Exception {
        this(address, port, store, principals, execution, workbench, pools, 500);
    }

    public PlatformServer(
            String address,
            int port,
            ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals,
            ExecutionLinks execution,
            WorkbenchApi workbench,
            StudioExecutors pools,
            long slowRequestMillis)
            throws Exception {
        this(address, port, store, principals, execution, workbench, pools, slowRequestMillis, peer -> true);
    }

    public PlatformServer(
            String address, int port, ConfigurationStore store,
            Map<String, WorkspacePrincipal> principals, ExecutionLinks execution,
            WorkbenchApi workbench, StudioExecutors pools, long slowRequestMillis,
            Predicate<InetAddress> trustedIngress) throws Exception {
        this.trustedIngress = Objects.requireNonNull(trustedIngress);
        this.slowRequestMillis = slowRequestMillis;
        this.store = store;
        this.principals = Map.copyOf(principals);
        this.execution = execution;
        this.workbench = workbench;
        server = HttpServer.create(new InetSocketAddress(address, port), 64);
        transport = pools.workers(Lane.TRANSPORT);
        executor = pools.workers(Lane.HTTP);
        // A knowledge request can hold an HTTP worker while its service calls back for data.
        callbackPool = pools.workers(Lane.KNOWLEDGE);
        streams = pools.workers(Lane.STREAM);
        streamChecks = pools.scheduler(Lane.STREAM_AUTH);
        server.setExecutor(transport);
        server.createContext("/", exchange -> dispatch(exchange, this::handle));
    }

    // Long-lived streams must not consume login or resource-list workers.
    private void dispatch(HttpExchange exchange, HttpHandler handler) {
        IngressPolicy.protect(exchange.getResponseHeaders());
        String path = exchange.getRequestURI().getPath();
        boolean stream =
                ExternalAgentApi.owns(path)
                        || ("GET".equals(exchange.getRequestMethod())
                                && path.matches("/api/mobile/(?:experience-)?channel/sessions/[0-9a-fA-F-]{36}/events")
                                && HttpApi.acceptsEvents(exchange.getRequestHeaders()))
                        || ("POST".equals(exchange.getRequestMethod())
                                && (path.matches("/api/agent-builder/sessions/[0-9a-fA-F-]{36}")
                                        || path.equals("/api/skill-builder/generate"))
                                && HttpApi.acceptsEvents(exchange.getRequestHeaders()))
                        || ("GET".equals(exchange.getRequestMethod())
                                && (path.matches("/api/agent-runs/[0-9a-fA-F-]{36}/stream")
                                        || path.matches("/api/runs/[A-Za-z0-9_-]{1,64}/events")
                                        || path.matches(
                                                "/v2/sessions/[A-Za-z0-9_-]{1,64}/events/stream")));
        var request = RequestLog.begin(exchange, slowRequestMillis);
        // The internal resolver authenticates its own data-plane socket peer and service token.
        boolean callback = handler instanceof KnowledgeClient;
        var peer = exchange.getRemoteAddress().getAddress();
        boolean trusted = handler instanceof KnowledgeClient client
                ? client.trusted(peer)
                : handler instanceof InternalModelAccess || handler instanceof InternalSkillAccess
                        || trustedIngress.test(peer);
        if (!trusted) {
            try {
                exchange.getResponseHeaders().set("Connection", "close");
                reply(exchange, 403, callback ? Map.of("code", "KNOWLEDGE_ACCESS_DENIED")
                        : errorBody(403, "INGRESS_DENIED"), request.id());
            } finally {
                request.finish(403);
                exchange.close();
            }
            return;
        }
        try {
            (callback ? callbackPool : stream ? streams : executor)
                    .execute(
                            () -> {
                                try (var ignored = MDC.putCloseable("requestId", request.id());
                                        var database = JdbcTiming.begin()) {
                                    request.dequeued();
                                    var admission =
                                            ingress.admit(
                                                    exchange.getRemoteAddress().getAddress(),
                                                    path,
                                                    exchange.getRequestHeaders());
                                    try {
                                        if (admission.status() != 0) {
                                            refuse(exchange, admission, request.id(), callback);
                                            return;
                                        }
                                        handler.handle(exchange);
                                    } catch (java.io.IOException disconnected) {
                                        request.failure(disconnected);
                                        exchange.close();
                                    } finally {
                                        ingress.finish(admission, exchange.getResponseCode());
                                        request.finish(exchange.getResponseCode(), database);
                                    }
                                }
                            });
        } catch (RejectedExecutionException overloaded) {
            try {
                reply(exchange, 503, callback ? Map.of("code", "KNOWLEDGE_BUSY")
                        : errorBody(503, "PLATFORM_BUSY"), request.id());
            } finally {
                request.finish(503);
                exchange.close();
            }
        }
    }

    private static void refuse(
            HttpExchange exchange, IngressPolicy.Admission admission, String requestId, boolean callback) {
        try {
            var headers = exchange.getResponseHeaders();
            if (admission.retrySeconds() > 0)
                headers.set("Retry-After", Long.toString(admission.retrySeconds()));
            headers.set("Connection", "close");
            reply(
                    exchange,
                    admission.status(),
                    callback ? Map.of("code", admission.status() == 429
                            ? "KNOWLEDGE_BUSY" : "KNOWLEDGE_INVALID_REQUEST")
                            : errorBody(admission.status(), admission.error()),
                    requestId);
        } finally {
            exchange.close();
        }
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void modelCredentials(InternalModelAccess handler) {
        server.createContext("/internal/agent-models/", exchange -> dispatch(exchange, handler));
        server.createContext(SessionFileAccess.PATH, exchange -> dispatch(exchange, handler));
        server.createContext(InternalToolAccess.PATH, exchange -> dispatch(exchange, handler));
    }

    public void skillExecution(InternalSkillAccess handler) {
        server.createContext(InternalSkillAccess.PATH, exchange -> dispatch(exchange, handler));
        server.createContext(io.agentstudio.platform.resources.PythonAnalysis.PATH,
                exchange -> dispatch(exchange, handler));
    }

    public void knowledgeCallbacks(KnowledgeClient handler) {
        if (!handler.configured()) return;
        server.createContext(KnowledgeClient.PATH, exchange -> dispatch(exchange, handler));
        streamChecks.scheduleWithFixedDelay(handler::expire, 1, 1, TimeUnit.MINUTES);
    }

    private void handle(HttpExchange exchange) {
        String requestId = MDC.get("requestId");
        int status = 500;
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            Object response;
            if (ExternalAgentApi.owns(path)) {
                if (workbench == null || workbench.externalAgents() == null)
                    throw new ConfigurationStore.Failure(503, "AGENT_RUNTIME_UNAVAILABLE");
                workbench.externalAgents().stream(exchange);
                status = exchange.getResponseCode();
                return;
            }
            if (path.equals("/healthz") && method.equals("GET")) {
                status = 200;
                response = Map.of("status", "up", "service", "studio-platform-java");
            } else if (path.startsWith("/api/")) {
                if (workbench == null)
                    throw new ConfigurationStore.Failure(503, "ACCOUNT_SERVICE_NOT_CONFIGURED");
                if (workbench.models() != null
                        && path.matches("/api/runs/[A-Za-z0-9_-]{1,64}/events")
                        && method.equals("GET")) {
                    workbench.identity().csrf(exchange);
                    var actor = workbench.identity().actor(exchange);
                    status = 200;
                    workbench.models().events(exchange, actor, path.split("/")[3]);
                    return;
                }
                var result = workbench.handle(exchange);
                status = result.status();
                response = result.body();
            } else {
                String bearer = exchange.getRequestHeaders().getFirst("Authorization");
                WorkspacePrincipal principal = authenticate(bearer);
                boolean accountAuthentication = bearer == null;
                if (accountAuthentication && workbench != null) {
                    workbench.identity().csrf(exchange);
                    principal = workbench.identity().actor(exchange).principal();
                }
                if (principal == null) throw new ConfigurationStore.Failure(401, "UNAUTHENTICATED");
                if (path.matches("/v2/sessions/[A-Za-z0-9_-]{1,64}/events/stream")
                        && method.equals("GET")) {
                    requireExecution();
                    String query = exchange.getRequestURI().getRawQuery();
                    if (query != null && !query.matches("after=[0-9]{1,18}"))
                        throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
                    long after = Long.parseLong(query == null ? "0" : query.substring(6));
                    String last = exchange.getRequestHeaders().getFirst("Last-Event-ID");
                    if (last != null) {
                        if (!last.matches("[0-9]{1,18}"))
                            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
                        after = Math.max(after, Long.parseLong(last));
                    }
                    WorkspacePrincipal initialPrincipal = principal;
                    AuthorizedStreamRelay.Authorization authorization =
                            accountAuthentication
                                    ? () ->
                                            workbench
                                                    .identity()
                                                    .actor(exchange)
                                                    .principal()
                                                    .equals(initialPrincipal)
                                    : null;
                    try (var stream =
                            execution.stream(principal, path.split("/")[3], Long.toString(after))) {
                        if (authorization != null && !authorization.valid())
                            throw new ConfigurationStore.Failure(401, "UNAUTHENTICATED");
                        status = 200;
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.getResponseHeaders().set("Cache-Control", "no-store");
                        exchange.sendResponseHeaders(200, 0);
                        try {
                            AuthorizedStreamRelay.copy(
                                    stream,
                                    exchange.getResponseBody(),
                                    authorization,
                                    streamChecks,
                                    15000);
                        } catch (java.io.IOException disconnected) {
                            /* Never re-dispatch a run after disconnect. */
                        }
                    }
                    return;
                }
                if (path.equals("/v2/agents") && method.equals("POST")) {
                    response =
                            store.save(
                                    principal,
                                    null,
                                    null,
                                    exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                                    HttpApi.body(exchange));
                    status = 201;
                } else if (path.equals("/v2/agents") && method.equals("GET")) {
                    response = store.list(principal);
                    status = 200;
                } else if (path.equals("/v2/resources") && method.equals("GET")) {
                    requireExecution();
                    String query = exchange.getRequestURI().getRawQuery();
                    if (query != null && !query.matches("agentId=[A-Za-z0-9_-]{1,64}"))
                        throw new ConfigurationStore.Failure(400, "INVALID_AGENT_ID");
                    response =
                            execution.resources(
                                    principal, query == null ? null : query.substring(8));
                    status = 200;
                } else if (path.matches(
                        "/v2/agents/[A-Za-z0-9_-]{1,64}(/revisions/[1-9][0-9]{0,18})?")) {
                    String[] segments = path.split("/");
                    String id = segments[3];
                    if (method.equals("GET")) {
                        response =
                                store.get(
                                        principal,
                                        id,
                                        segments.length == 6 ? Long.valueOf(segments[5]) : null);
                        status = 200;
                    } else if (method.equals("PUT") && segments.length == 4) {
                        String query = exchange.getRequestURI().getRawQuery();
                        if (query == null || !query.matches("expectedRevision=[1-9][0-9]{0,17}"))
                            throw new ConfigurationStore.Failure(400, "EXPECTED_REVISION_REQUIRED");
                        response =
                                store.save(
                                        principal,
                                        id,
                                        Long.valueOf(query.substring(17)),
                                        exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                                        HttpApi.body(exchange));
                        status = 200;
                    } else throw new ConfigurationStore.Failure(405, "METHOD_NOT_ALLOWED");
                } else if (path.equals("/v2/sessions") && method.equals("POST")) {
                    requireExecution();
                    var input = HttpApi.body(exchange);
                    String revision = input.path("configurationRevision").asText();
                    if (!revision.matches("[1-9][0-9]{0,17}")
                            || !input.path("agentId").asText().matches("[A-Za-z0-9_-]{1,64}"))
                        throw new ConfigurationStore.Failure(400, "INVALID_SESSION_CONFIGURATION");
                    response =
                            execution.createSession(
                                    principal,
                                    input.path("agentId").asText(),
                                    Long.parseLong(revision),
                                    exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    status = 201;
                } else if (path.matches(
                        "/v2/sessions/[A-Za-z0-9_-]{1,64}(/(events|messages|cancel|evidence))?")) {
                    requireExecution();
                    String[] segments = path.split("/");
                    String id = segments[3];
                    if (segments.length == 4 && method.equals("GET")) {
                        response = execution.session(principal, id);
                        status = 200;
                    } else if (segments.length == 4 && method.equals("DELETE")) {
                        response = execution.closeSandbox(principal, id);
                        status = 200;
                    } else if (segments.length == 5
                            && segments[4].equals("evidence")
                            && method.equals("GET")) {
                        response = execution.evidence(principal, id);
                        status = 200;
                    } else if (segments.length == 5
                            && segments[4].equals("events")
                            && method.equals("GET")) {
                        String query = exchange.getRequestURI().getRawQuery();
                        if (query != null && !query.matches("after=[0-9]{1,18}"))
                            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
                        response =
                                execution.events(
                                        principal, id, query == null ? null : query.substring(6));
                        status = 200;
                    } else if (segments.length == 5
                            && segments[4].equals("messages")
                            && method.equals("POST")) {
                        var message = HttpApi.body(exchange, 4 << 20);
                        response =
                                execution.send(
                                        principal,
                                        id,
                                        exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                                        message.path("text").asText(), execution.files(message));
                        status = 202;
                    } else if (segments.length == 5
                            && segments[4].equals("cancel")
                            && method.equals("POST")) {
                        response =
                                execution.cancel(
                                        principal,
                                        id,
                                        HttpApi.body(exchange).path("runId").asText());
                        status = 202;
                    } else throw new ConfigurationStore.Failure(405, "METHOD_NOT_ALLOWED");
                } else throw new ConfigurationStore.Failure(404, "NOT_FOUND");
            }
            if (status == 304) {
                exchange.sendResponseHeaders(304, -1);
            } else if (response instanceof HttpApi.EventStream stream) {
                stream.write(exchange, () -> workbench.identity().actor(exchange).principal());
            } else if (response instanceof HttpApi.StreamBinary stream) {
                writeStream(exchange, status, stream);
            } else if (response instanceof HttpApi.Binary binary) {
                exchange.getResponseHeaders().set("Content-Type", binary.type());
                if (!exchange.getResponseHeaders().containsKey("Cache-Control"))
                    exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
                exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                exchange.sendResponseHeaders(status, binary.bytes().length);
                exchange.getResponseBody().write(binary.bytes());
            } else reply(exchange, status, response, requestId);
        } catch (ConfigurationStore.Failure e) {
            status = e.status;
            if (status == 413) exchange.getResponseHeaders().set("Connection", "close");
            var error = errorBody(status, e.getMessage());
            if (e instanceof ModelParameters.MemberFailure member) {
                error.put("memberIndex", member.memberIndex())
                        .put("parameterLabel", member.parameterLabel())
                        .put("message", member.guidance());
            }
            reply(exchange, status, error, requestId);
        } catch (Exception e) {
            status = 500;
            reply(exchange, status, errorBody(status, "PLATFORM_UNAVAILABLE"), requestId);
            RequestLog.error(e);
        } finally {
            exchange.close();
        }
    }

    private static void writeStream(
            HttpExchange exchange, int status, HttpApi.StreamBinary response) throws Exception {
        try (response) {
            exchange.getResponseHeaders().set("Content-Type", response.type());
            exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(status, response.length());
            long remaining = response.length();
            byte[] buffer = new byte[65536];
            while (remaining > 0) {
                int count =
                        response.stream().read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) throw new java.io.EOFException("ASSET_READ_INCOMPLETE");
                if (count == 0) continue;
                exchange.getResponseBody().write(buffer, 0, count);
                remaining -= count;
            }
        }
    }

    private void requireExecution() {
        if (execution == null)
            throw new ConfigurationStore.Failure(503, "OFFICIAL_SERVICE_NOT_CONFIGURED");
    }

    private WorkspacePrincipal authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return null;
        byte[] candidate = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        for (var entry : principals.entrySet())
            if (MessageDigest.isEqual(candidate, entry.getKey().getBytes(StandardCharsets.UTF_8)))
                return entry.getValue();
        return null;
    }

    // Publishing and rolling back both load a fixed configuration before changing the active version.
    // Only translate known causes. Never concatenate the execution service's reason into public text.
    private static String publicationLoadMessage(String reason) {
        return switch (reason) {
            case "AGENTSCOPE_NATIVE_UNAVAILABLE", "AGENTSCOPE_NATIVE_SCRIPT_UNSUPPORTED",
                    "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED", "MANAGED_SCRIPT_DEBUG_ONLY" -> errorMessage(reason);
            case "AGENT_RUNTIME_UNAVAILABLE", "AGENT_RUNTIME_MISMATCH" -> "正式版未切换。" + errorMessage(reason);
            case "FIXED_TEAM_REQUIRES_AGENTSCOPE" ->
                    "此版本含多成员团队。请返回编排，选择 AgentScope 或改为单智能体后保存。";
            case "MEMORY_REQUIRES_AGENTSCOPE" ->
                    "此版本含长期记忆配置。请选用支持该配置的 AgentScope 版本。";
            case "EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE" ->
                    "此版本的执行设置需要 AgentScope。请返回编排，选择兼容的执行底座后保存。";
            case "SANDBOX_UNSUPPORTED_TEAM" ->
                    "当前运行环境只支持单个智能体，无法发布多成员团队。请返回编排，只保留一个成员，保存后重新发布。"
                            + "如需保留团队，请联系管理员启用支持团队的运行环境。";
            case "SANDBOX_UNSUPPORTED_MEMORY", "MEMORY_RUNTIME_NOT_ENABLED" ->
                    "当前运行环境不支持此版本的长期记忆配置。请联系管理员检查记忆绑定和运行环境。";
            case "SANDBOX_UNSUPPORTED_TEAM_OR_MEMORY" ->
                    "当前运行环境不支持多成员团队或长期记忆。请联系管理员核对这个版本的成员和记忆配置。";
            case "SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY" ->
                    "当前运行环境不支持此执行设置。请返回编排，选择「自主执行」，清空「执行限制」中的超时和 Token 上限，保存后重新发布。";
            case "SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET" ->
                    "当前运行环境不支持所选模型或轮次。请返回编排，选择可用模型，将最大轮次设为 1 至 32，保存后重新发布。";
            case "SANDBOX_UNSUPPORTED_TOOL_POLICY" ->
                    "当前运行环境不支持此工具授权。请返回编排，核对 Skills、MCP 工具的版本和授权后保存。";
            case "SANDBOX_SCRIPT_DISABLED" ->
                    "当前运行环境未启用脚本执行。请返回编排，检查 Skill 的沙箱权限后保存，或联系管理员确认脚本执行权限。";
            case "OFFICIAL_SCOPE_NOT_PROVISIONED", "OFFICIAL_SCOPE_MISMATCH" ->
                    "当前空间无法使用指定的执行环境。请联系管理员核对空间授权和执行服务配置。";
            case "CONFIGURATION_VERSION_MISMATCH" ->
                    "加载的配置与所选版本不一致。请刷新版本记录，核对要使用的版本。";
            default -> "执行服务未能加载智能体配置。请联系管理员检查执行服务和该版本的配置。";
        };
    }

    // Keep machine-readable identifiers separate from public copy, including early rejections.
    static ObjectNode errorBody(int status, String code) {
        String fallback = switch (status) {
            case 401 -> "身份验证失败，请检查登录状态或访问凭据。";
            case 403 -> ACCESS_DENIED;
            case 413 -> "提交内容过大，请减少内容或缩小文件后重试。";
            case 429 -> RATE_LIMITED;
            default -> SERVICE_UNAVAILABLE;
        };
        return ConfigurationStore.JSON.createObjectNode()
                .put("error", code)
                .put("code", code)
                .put("message", errorMessage(code, fallback));
    }

    static String errorMessage(String code) {
        return errorMessage(code, SERVICE_UNAVAILABLE);
    }

    private static String errorMessage(String code, String fallback) {
        if (code == null || code.isBlank()) return fallback;
        String loadPrefix = "PUBLICATION_LOAD_FAILED_";
        if (code.startsWith(loadPrefix)) {
            return publicationLoadMessage(code.substring(loadPrefix.length()));
        }
        return switch (code) {
            case "AGENTSCOPE_NATIVE_UNAVAILABLE" ->
                    "此配置需要 AgentScope 原生服务，请联系管理员检查连接和授权。";
            case "AGENTSCOPE_NATIVE_SCRIPT_UNSUPPORTED" ->
                    "此环境没有接入原生脚本工具。请检查沙箱和原生工具服务，启用后新建调试会话。";
            case "MANAGED_SCRIPT_DEBUG_ONLY" ->
                    "团队脚本目前仅在个人调试会话中可用。请在编排中检查 Skill 的沙箱权限后再发布。";
            case "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED" ->
                    "此会话未启用附件。请在工作台新建调试会话，或移除附件后重试。";
            case "PUBLICATION_CONFIGURATION_MISMATCH" ->
                    "当前发布版本与执行服务中的智能体配置不一致。请刷新广场，若仍无法发送，请联系发布者核对版本并重新发布。";
            case "PUBLICATION_LOAD_FAILED" -> publicationLoadMessage("");
            case "PUBLICATION_LOAD_RECEIPT_INVALID" ->
                    "无法确认执行服务加载的版本，正式版未切换。请联系管理员核对执行服务的配置回执。";
            case "PUBLICATION_POINTER_CONFLICT" ->
                    "当前正式版已变化。请刷新版本记录，核对最新正式版后再操作。";
            case "AGENT_RUNTIME_UNAVAILABLE" ->
                    "所选执行底座暂不可用。请联系管理员检查网关中的底座启用状态和服务连接。";
            case "AGENT_RUNTIME_MISMATCH" ->
                    "网关返回的执行底座与所选版本不一致。请联系管理员核对底座配置。";
            case "AGENT_RELEASE_NOT_FOUND" -> "找不到所选正式版或无权访问。请刷新版本记录并重新选择。";
            case "AGENT_DEPLOYMENT_NOT_FOUND" -> "当前发布记录不可用。请刷新并确认智能体已发布。";
            case "CANCEL_RESULT_UNKNOWN" -> "取消结果尚未确认，请查看运行状态，避免重复取消。";
            case "DELIVERY_RESULT_UNKNOWN", "BUILDER_DELIVERY_RESULT_UNKNOWN" ->
                    "提交结果尚未确认，请先核对原请求，避免重复提交。";
            case "UNAUTHENTICATED" -> "请登录后继续";
            case "LOGIN_FAILED" -> "手机号或密码错误";
            case "CAPTCHA_INVALID" -> "验证码错误、已使用或已过期，请刷新后重试";
            case "RATE_LIMITED", "MODEL_DIRECTORY_RATE_LIMITED", "MODEL_HTTP_429" -> RATE_LIMITED;
            case "WORKSPACE_FORBIDDEN", "TENANT_FORBIDDEN", "RESOURCE_FORBIDDEN" -> ACCESS_DENIED;
            case "INGRESS_DENIED" -> "当前网络无法访问此服务，请联系管理员确认访问范围。";
            case "LAST_ADMIN_REQUIRED" -> "必须保留至少一名启用的管理员";
            case "RESOURCE_NOT_FOUND" -> "资源不存在或无权访问";
            case "RESOURCE_VERSION_CONFLICT" -> "内容已被修改，请刷新后重试";
            case "PARAMETER_UNSUPPORTED" -> "当前模型不支持所选参数，请检查模型参数或恢复默认。";
            case "PARAMETER_DISABLED" -> "当前模式下不能使用所选参数，请检查其他参数设置。";
            case "PARAMETER_TYPE", "PARAMETER_RANGE", "PARAMETER_STEP", "INVALID_PARAMETER_VALUE" ->
                    "参数值无效，请检查参数类型、范围和步长。";
            case "ACCOUNT_EXISTS" -> "账号已存在，不会覆盖密码";
            case "CROSS_ORIGIN_DENIED" -> "跨源请求已拒绝";
            default -> code.endsWith("_UNKNOWN") || code.endsWith("_UNCONFIRMED")
                    ? "操作结果尚未确认，请先核对状态，避免重复提交。"
                    : fallback;
        };
    }

    private static void discardPendingUpload(HttpExchange exchange) throws java.io.IOException {
        // Never wait for a full rejected upload. Only read buffered, fixed-length bytes.
        if (!exchange.getRequestHeaders().containsKey("Content-Length")) return;
        var input = exchange.getRequestBody();
        if (input.available() == 0) return;
        byte[] buffer = new byte[16384];
        int budget = 2 * 1024 * 1024;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
        while (budget > 0 && System.nanoTime() - deadline < 0) {
            int available = Math.min(input.available(), Math.min(buffer.length, budget));
            if (available <= 0) break;
            int consumed = input.read(buffer, 0, available);
            if (consumed <= 0) break;
            budget -= consumed;
        }
    }

    private static void reply(
            HttpExchange exchange, int status, Object response, String requestId) {
        try {
            byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Request-ID", requestId);
            exchange.sendResponseHeaders(status, bytes.length);
            var responseBody = exchange.getResponseBody();
            responseBody.write(bytes);
            if (status == 413) {
                // Send the rejection before closing a socket that may still have upload data in
                // flight.
                responseBody.flush();
                discardPendingUpload(exchange);
            }
        } catch (java.io.IOException ignored) {
            /* Client disconnect is not a reason to repeat a mutation. */
        }
    }

    @Override
    public void close() {
        server.stop(0);
        StudioExecutors.stop(transport, executor, streams, callbackPool, streamChecks);
    }
}
