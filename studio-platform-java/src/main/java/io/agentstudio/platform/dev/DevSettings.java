package io.agentstudio.platform.dev;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.migration.PlatformBaseline;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Explicit local development only. No interpolation, environment imports or secret-bearing diagnostics. */
final class DevSettings {
    static final String FILE = "application-dev.yml";
    private static final String TEMPLATE = "studio-deploy/application-dev.example.yml";
    private final Map<String, Object> values;

    private DevSettings(Map<String, Object> values) { this.values = values; }

    static void init(Path root, Path dir, boolean fresh) throws Exception {
        var local = dir.getParent();
        if (Files.notExists(local, NOFOLLOW_LINKS)) PrivateFiles.createDirectory(local);
        if (!Files.isDirectory(local, NOFOLLOW_LINKS)) throw problem(".local 必须是真实目录");
        if (Files.exists(dir, NOFOLLOW_LINKS)) throw problem(".local/dev 已存在，原配置已保留。");
        String template = Files.readString(root.resolve(TEMPLATE));
        if (fresh) {
            for (String field : new String[]{"resourceKey", "keyBase64", "keyBase64"}) {
                String key = Base64.getEncoder().encodeToString(Passwords.random(32));
                template = template.replaceFirst(field + ": ''", field + ": '" + key + "'");
            }
        }
        PrivateFiles.createDirectory(dir);
        Files.writeString(PrivateFiles.createFile(dir.resolve(FILE)), template);
        if (fresh) {
            Files.writeString(PrivateFiles.createFile(dir.resolve("platform.sql")), PlatformBaseline.ddl("agent_studio_test"));
            Files.writeString(PrivateFiles.createFile(dir.resolve("runtime.sql")),
                    "CREATE DATABASE studio_runtime_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;\n"
                    + "USE studio_runtime_test;\n"
                    + Files.readString(root.resolve("studio-agent-java/src/main/resources/db/runtime/schema.sql")));
        }
    }

    static DevSettings read(Path root, Path dir) throws IOException {
        Path file = dir.resolve(FILE);
        if (!Files.isDirectory(dir.getParent(), NOFOLLOW_LINKS) || !Files.isRegularFile(file, NOFOLLOW_LINKS))
            throw problem("缺少 .local/dev/" + FILE + "，请先执行 dev init 或 dev init-new。");
        PrivateFiles.requireDirectory(dir);
        if (PrivateFiles.requireFile(file) > 16384) throw problem("配置文件不能超过 16 KiB");
        var values = parse(Files.readString(file));
        var defaults = parse(Files.readString(root.resolve(TEMPLATE)));
        if (!defaults.keySet().containsAll(values.keySet()))
            throw problem("配置文件 " + FILE + " 含未知字段，请对照 " + TEMPLATE);
        defaults.putAll(values);
        return new DevSettings(defaults);
    }

    private static Map<String,Object> parse(String text) {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(4);
        try {
            Map<String, Object> result = new HashMap<>();
            Map<?, ?> document = new Yaml(new SafeConstructor(options)).load(text);
            for (var section : document.entrySet()) {
                for (var item : ((Map<?, ?>) section.getValue()).entrySet()) {
                    Object v = item.getValue();
                    if (!(v instanceof String || v instanceof Integer || v instanceof Boolean))
                        throw new IllegalArgumentException();
                    result.put(section.getKey() + "." + item.getKey(), v);
                }
            }
            return result;
        } catch (RuntimeException invalid) {
            throw problem("无法读取 " + FILE + "，请检查缩进、重复字段和字符串引号。");
        }
    }

    String text(String field) {
        if (!(values.get(field) instanceof String value) || value.isBlank() || value.indexOf('\0') >= 0)
            throw problem("请在 .local/dev/" + FILE + " 中填写 " + field);
        return value;
    }

    boolean flag(String field) {
        if (values.get(field) instanceof Boolean value) return value;
        throw problem(field + " 只能填写 true 或 false");
    }

    int number(String field) {
        int max = field.endsWith("node") || field.endsWith("workerId") ? 1023 : 65535;
        if (values.get(field) instanceof Integer value && value >= 1 && value <= max) return value;
        throw problem(field + " 需要填写 1 到 " + max + " 之间的整数");
    }

    private String key(String field) {
        String value = text(field);
        try {
            byte[] data = Base64.getDecoder().decode(value);
            if (data.length == 32 && !java.util.Arrays.equals(data, new byte[32]))
                return Base64.getEncoder().encodeToString(data);
        } catch (IllegalArgumentException ignored) { }
        throw problem(field + " 必须是 32 字节密钥的 Base64 编码");
    }

    private void database(String section, String database) {
        String jdbc = text(section + ".jdbcUrl");
        if (!jdbc.matches("jdbc:mysql://(127[.]0[.]0[.]1:[0-9]{1,5}/" + database + "[?]sslMode=REQUIRED"
                + "|[A-Za-z0-9.-]+:[0-9]{1,5}/" + database + "[?]sslMode=VERIFY_IDENTITY)"))
            throw problem("请检查 " + section + ".jdbcUrl 的库名和端口，远程 MySQL 需要 sslMode=VERIFY_IDENTITY。");
        int port = Integer.parseInt(jdbc.substring(jdbc.lastIndexOf(':') + 1, jdbc.indexOf('/', "jdbc:mysql://".length())));
        if (port < 1 || port > 65535) throw problem(section + ".jdbcUrl 端口超出范围");
        if (text(section + ".username").strip().equalsIgnoreCase("root"))
            throw problem("请为 " + section + " 配置独立的非 root 数据库账号");
        text(section + ".password");
    }

    void validate(boolean runtime) {
        database("platform", "[a-z][a-z0-9_]{0,58}");
        number("platform.node");
        var ports = new java.util.HashSet<Integer>();
        for (String field : Set.of("platform.webPort", "platform.port", "platform.modelGatewayPort", "runtime.port", "runtime.eventPort")) {
            if (!runtime && field.startsWith("runtime.")) continue;
            if (!ports.add(number(field))) throw problem("各服务监听端口不能重复，请检查 " + FILE);
        }
        String master = key("platform.resourceKey");
        if (!runtime) return;
        database("runtime", "studio_runtime_[a-z0-9_]{1,48}");
        if (text("runtime.jdbcUrl").split("[?]")[0].equals(text("platform.jdbcUrl").split("[?]")[0]))
            throw problem("执行网关需要独立的 MySQL 库");
        number("runtime.workerId");
        flag("runtime.pi");
        String storage = key("runtime.keyBase64"), cache = key("redis.keyBase64");
        if (master.equals(storage) || master.equals(cache) || cache.equals(storage))
            throw problem("平台、执行网关和 Redis 必须使用不同的密钥");
        number("redis.port");
        text("redis.password");
        if (!text("redis.prefix").matches("[A-Za-z0-9][A-Za-z0-9_-]{0,47}")) throw problem("redis.prefix 格式有误");
        if (!text("redis.host").matches("[A-Za-z0-9.:-]{1,253}")) throw problem("redis.host 格式有误");
        if (!"".equals(values.get("redis.username"))) text("redis.username");
        if (!flag("redis.tls") && !Set.of("127.0.0.1","::1").contains(text("redis.host")))
            throw problem("远程 Redis 要求 redis.tls=true");
    }

    Map<String, Object> storage(String section) {
        if (!Set.of("runtime", "redis").contains(section)) throw problem("存储配置分组无效");
        var fields = section.equals("runtime")
                ? Set.of("jdbcUrl", "username", "password", "workerId", "keyBase64")
                : Set.of("host", "port", "username", "password", "tls", "prefix", "keyBase64");
        Map<String,Object> settings = new HashMap<>();
        values.forEach((field,value) -> {
            if (!field.startsWith(section + ".")) return;
            String name = field.substring(section.length() + 1);
            if (fields.contains(name) && !value.equals("")) settings.put(name, value);
        });
        return settings;
    }

    static InvalidSetting problem(String reason) {
        return new InvalidSetting(reason);
    }
    static final class InvalidSetting extends IllegalArgumentException {
        private InvalidSetting(String reason) { super(reason); }
    }
}
