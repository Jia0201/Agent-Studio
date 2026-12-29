package io.agentstudio.platform.dev;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.agentstudio.platform.dev.DevSettings.problem;

/** Launch each selected JVM with its own credentials and a minimal environment. */
final class DevServices implements AutoCloseable {
    private static final String LOOPBACK = "127.0.0.1";
    private static final boolean WINDOWS = File.separatorChar == '\\';
    private final Path root, scratch;
    private final DevSettings settings;
    private final List<Path> files = new ArrayList<>();
    private final List<Process> children = new ArrayList<>();
    final Map<String,String> platform, runtime = new HashMap<>(), knowledge = new HashMap<>();
    private boolean closed;

    DevServices(Path root, Path dir, DevSettings settings) throws IOException {
        this.root = root;
        this.settings = settings;
        platform = new HashMap<>(database(settings));
        scratch = PrivateFiles.createDirectory(dir.resolve("run-" + UUID.randomUUID()));
    }

    static Map<String,String> database(DevSettings settings) {
        return Map.of("STUDIO_ENV", "development",
                "STUDIO_MYSQL_URL", settings.text("platform.jdbcUrl"),
                "STUDIO_MYSQL_USER", settings.text("platform.username"),
                "STUDIO_MYSQL_PASSWORD", settings.text("platform.password"));
    }

    private String write(String name, Object value) throws IOException {
        Path file = PrivateFiles.createFile(scratch.resolve(name));
        files.add(file);
        Files.writeString(file, value instanceof String text ? text : ConfigurationStore.JSON.writeValueAsString(value),
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        return file.toString();
    }

    void prepare(boolean enableRuntime) throws IOException {
        String origin = "http://" + LOOPBACK + ":" + settings.number("platform.webPort");
        platform.put("STUDIO_PLATFORM_BIND_ADDRESS", LOOPBACK);
        platform.put("STUDIO_PLATFORM_PORT", String.valueOf(settings.number("platform.port")));
        platform.put("STUDIO_SNOWFLAKE_NODE", String.valueOf(settings.number("platform.node")));
        platform.put("STUDIO_RESOURCE_KEY_FILE", write("resource-key", settings.text("platform.resourceKey")));
        platform.put("STUDIO_ACCOUNT_CONFIG_FILE", write("accounts.json", Map.of(
                "origins", List.of(origin), "secureCookie", false, "testEndpoints", List.of())));
        platform.put("STUDIO_MOBILE_PUBLIC_BASE_URL", "http://127.0.0.1:5181");
        platform.put("STUDIO_MOBILE_AUDIENCE_ORIGINS", "http://127.0.0.1:5181");
        platform.put(GatewayEndpoint.TOKEN_ENV, Passwords.token());
        platform.put(GatewayEndpoint.PORT_ENV, String.valueOf(settings.number("platform.modelGatewayPort")));
        platform.put("STUDIO_SESSION_SANDBOX_MODE", "execution");
        if (settings.hasAssets()) {
            platform.put("STUDIO_ASSET_CONFIG_FILE", write("assets.json", Map.of(
                    "endpoint", settings.text("assets.endpoint"), "bucket", settings.text("assets.bucket"),
                    "accessKey", settings.text("assets.accessKey"), "secretKey", settings.text("assets.secretKey"))));
            platform.put("STUDIO_KNOWLEDGE_BUCKET", settings.text("knowledge.bucket"));
        }
        String platformOrigin = "http://" + LOOPBACK + ":" + settings.number("platform.port");
        if (settings.flag("knowledge.enabled")) {
            String port = String.valueOf(settings.number("knowledge.port"));
            String token = Passwords.token();
            platform.put("STUDIO_KNOWLEDGE_PORT", port);
            platform.put("STUDIO_KNOWLEDGE_URL", "http://" + LOOPBACK + ":" + port);
            platform.put("STUDIO_KNOWLEDGE_SERVICE_TOKEN", token);
            knowledge.put("STUDIO_ENV", "development");
            knowledge.put("STUDIO_KNOWLEDGE_BIND", LOOPBACK);
            knowledge.put("STUDIO_KNOWLEDGE_PORT", port);
            knowledge.put("STUDIO_KNOWLEDGE_SERVICE_TOKEN", token);
            knowledge.put("STUDIO_PLATFORM_RESOURCE_URL", platformOrigin);
            settings.configureElastic(knowledge);
        }
        if (!enableRuntime) return;

        String runtimeOrigin = "http://" + LOOPBACK + ":" + settings.number("runtime.port");
        String events = String.valueOf(settings.number("runtime.eventPort"));
        platform.put("STUDIO_AGENT_EVENT_WS_PORT", events);
        runtime.put("STUDIO_AGENT_EVENT_WS_PORT", events);
        runtime.put("STUDIO_AGENT_RUNTIME_PORT", String.valueOf(settings.number("runtime.port")));
        runtime.put(GatewayEndpoint.PORT_ENV, platform.get(GatewayEndpoint.PORT_ENV));
        String token = Passwords.token(), internal = Passwords.token(), resource = Passwords.token();
        platform.put("STUDIO_PLATFORM_RESOURCE_TOKEN", resource);
        platform.put("STUDIO_TRUSTED_GATEWAY_ORIGIN", runtimeOrigin);
        platform.put("STUDIO_TRUSTED_DATAPLANE_ORIGIN", runtimeOrigin);
        platform.put("STUDIO_OFFICIAL_INTEGRATION_FILE", write("integration.json", Map.of(
                "baseUrl", runtimeOrigin, "runtimeBaseUrl", runtimeOrigin, "token", token, "internalToken", internal,
                "scopes", List.of(), "resources", Map.of("models", List.of(), "mcpBindings", List.of(), "vaultIds", List.of()))));
        runtime.put("STUDIO_ENV", "development");
        runtime.put("STUDIO_SESSION_SANDBOX_MODE", "execution");
        runtime.put("STUDIO_PLATFORM_RESOURCE_URL", platformOrigin);
        runtime.put("STUDIO_PLATFORM_RESOURCE_TOKEN", resource);
        runtime.put(GatewayEndpoint.TOKEN_ENV, platform.get(GatewayEndpoint.TOKEN_ENV));
        runtime.put("STUDIO_AGENT_RUNTIME_TOKEN", token);
        runtime.put("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", internal);
        runtime.put("STUDIO_RUNTIME_STORAGE_FILE", write("storage.json", settings.storage("runtime")));
        runtime.put("STUDIO_RUNTIME_REDIS_FILE", write("redis.json", settings.storage("redis")));
        runtime.put("STUDIO_AGENT_ENABLED_RUNTIMES", "agentscope,google-adk");
        if (settings.flag("runtime.pi")) {
            Path sdk = root.resolve("studio-agent-java/pi-native");
            if (!Files.isRegularFile(sdk.resolve("node_modules/@earendil-works/pi-coding-agent/package.json")))
                throw problem("请先在 studio-agent-java/pi-native 运行 npm ci --ignore-scripts");
            runtime.put("STUDIO_PI_SDK_DIR", sdk.toString());
            runtime.put("STUDIO_PI_NODE", findNode());
            runtime.put("STUDIO_AGENT_ENABLED_RUNTIMES", "agentscope,pi,google-adk");
        }
    }

    private static String findNode() throws IOException {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            Path node = Path.of(dir).resolve(WINDOWS ? "node.exe" : "node");
            if (node.isAbsolute() && Files.isRegularFile(node) && Files.isExecutable(node))
                return node.toRealPath().toString();
        }
        throw problem("Pi 需要 Node.js 24.18.x，请检查 PATH。");
    }

    private static void checkPort(int port) {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(LOOPBACK, port));
        } catch (IOException e) {
            throw problem("本机端口 " + port + " 无法使用，请检查是否已启动其他服务。");
        }
    }

    void start() throws Exception {
        checkPort(settings.number("platform.port"));
        checkPort(settings.number("platform.modelGatewayPort"));
        var hook = new Thread(this::close, "studio-dev-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            if (!knowledge.isEmpty()) startKnowledge();
            if (!runtime.isEmpty()) {
                checkPort(settings.number("runtime.port"));
                checkPort(settings.number("runtime.eventPort"));
                Path target = root.resolve("output/dev-build/studio-agent-java");
                Path jar = target.resolve("studio-agent-java-0.1.0.jar");
                if (!Files.isRegularFile(jar) || !Files.isDirectory(target.resolve("runtime-libs")))
                    throw problem("请先在项目根目录执行 dev start 构建 Agent 执行服务。");
                launch(runtime, "-cp", jar + File.pathSeparator + target.resolve("runtime-libs") + File.separator + "*",
                        "io.agentstudio.agent.runtime.gateway.AgentRuntimeMain");
            }
            String classpath = System.getProperty("java.class.path");
            if (StudioDev.class.getName().equals(System.getProperty("loader.main")))
                launch(platform, "-jar", classpath);
            else
                launch(platform, "-cp", classpath, "io.agentstudio.platform.bootstrap.PlatformApplication");
            System.out.println("正在启动平台，健康检查 http://" + LOOPBACK + ":" + settings.number("platform.port") + "/healthz");
            var exited = (Process) CompletableFuture.anyOf(
                    children.stream().map(Process::onExit).toArray(CompletableFuture[]::new)).join();
            // Ctrl+C can reach a child JVM before this launcher's shutdown hook runs.
            switch (exited.exitValue()) {
                case 0, 130, 143, 0xC000013A -> { return; }
                default -> throw problem("开发服务启动失败，请检查上方日志。");
            }
        } finally {
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException stopping) { /* exiting */ }
        }
    }

    private void startKnowledge() throws IOException, InterruptedException {
        checkPort(settings.number("knowledge.port"));
        Path jar = root.resolve("output/dev-build/studio-knowledge-java/studio-knowledge-java-0.1.0.jar");
        if (!Files.isRegularFile(jar)) throw problem("请先在项目根目录执行 dev platform 构建知识服务。");
        Process process = launch(knowledge, "-Djava.awt.headless=true", "-jar", jar.toString());
        var ready = URI.create(platform.get("STUDIO_KNOWLEDGE_URL") + "/readyz").toURL();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (process.isAlive() && System.nanoTime() < deadline) {
            var connection = (HttpURLConnection) ready.openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(500);
            connection.setReadTimeout(1000);
            try {
                if (connection.getResponseCode() == 200) {
                    System.out.println("知识服务已就绪 " + ready);
                    return;
                }
            } catch (IOException starting) {
                // Spring has not bound the private listener yet.
            } finally {
                connection.disconnect();
            }
            process.waitFor(200, TimeUnit.MILLISECONDS);
        }
        throw problem("知识服务未就绪，请检查上方启动日志或 knowledge.port 配置。");
    }

    private synchronized Process launch(Map<String,String> values, String... args) throws IOException {
        if (closed) throw problem("启动已取消。");
        var java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java");
        var builder = new ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8").directory(root.toFile()).inheritIO();
        builder.command().addAll(List.of(args));
        var env = builder.environment();
        env.clear();
        for (String key : List.of("PATH", "HOME", "TMPDIR", "TEMP", "TMP", "USERPROFILE", "SystemRoot",
                "SystemDrive", "WINDIR", "USER", "USERNAME", "LANG", "LC_ALL", "LOCALAPPDATA", "APPDATA")) {
            String value = System.getenv(key);
            if (value != null) env.put(key, value);
        }
        env.putAll(values);
        Process child = builder.start();
        children.add(child);
        return child;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        children.forEach(Process::destroy);
        for (Process child : children) {
            try {
                if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException e) {
                child.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        try {
            for (Path file : files) Files.deleteIfExists(file);
            Files.deleteIfExists(scratch);
        } catch (IOException error) {
            System.err.println("未能清理本次临时配置，请检查 .local/dev/run-* 目录。");
        }
    }
}
