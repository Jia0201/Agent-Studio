package io.agentstudio.platform.dev;

import com.zaxxer.hikari.HikariDataSource;
import io.agentstudio.platform.config.DatabaseConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.StudioIds;
import io.agentstudio.platform.persistence.shard.ModelEventShards;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;

import static io.agentstudio.platform.dev.DevSettings.problem;

/** Opt-in entry point for local development. The deployed application never reads development files. */
public final class StudioDev {
    private StudioDev() {}

    public static void main(String[] args) {
        try {
            Path root = Path.of("").toAbsolutePath().normalize();
            if (root.endsWith("studio-platform-java")) root = root.getParent();
            run(root, args);
            return;
        } catch (DevSettings.InvalidSetting exception) {
            System.err.println(exception.getMessage());
        } catch (Exception failure) {
            // Configuration parsers and drivers can include private values in exception messages.
            System.err.println("本地启动失败 (" + failure.getClass().getSimpleName()
                    + ")，请检查 .local/dev 文件权限、数据库连接及初始化状态。");
        }
        System.exit(1);
    }

    static void run(Path root, String... args) throws Exception {
        if (!"development".equals(System.getenv().getOrDefault("STUDIO_ENV", "development")))
            throw problem("dev 只用于本地开发，请在未设置 STUDIO_ENV 的终端运行。");
        String command = args.length == 0 ? "start" : args[0];
        if (args.length > 1 || !Set.of("init", "init-new", "platform", "start", "account", "check").contains(command))
            throw problem("Usage: dev [init|init-new|check|account|platform|start]");
        var dir = root.resolve(".local/dev");
        if (command.startsWith("init")) {
            boolean fresh = command.equals("init-new");
            DevSettings.init(root, dir, fresh);
            System.out.println("请填写 .local/dev/application-dev.yml");
            if (fresh) System.out.println("已生成独立密钥和建库脚本。请先在空的 MySQL 实例执行 platform.sql，按需执行 runtime.sql。");
            return;
        }
        var settings = DevSettings.read(root, dir);
        boolean runtime = (command.equals("check") || command.equals("start")) && settings.flag("runtime.enabled");
        settings.validate(runtime);
        if (command.equals("account")) {
            createAccount(dir, settings);
            return;
        }
        try (var services = new DevServices(root, dir, settings)) {
            services.prepare(runtime);
            if (command.equals("check")) {
                System.out.println("本地配置检查通过（离线），已启用平台"
                        + (services.knowledge.isEmpty() ? "" : "、知识服务")
                        + (runtime ? "、Agent 执行服务" : "") + "。");
                if (!services.knowledge.isEmpty() && !settings.hasAssets())
                    System.out.println("尚未配置对象存储，上传知识库文件前请填写 assets 并创建独立私有桶。");
                return;
            }
            services.start();
        }
    }

    private static void createAccount(Path dir, DevSettings settings) throws Exception {
        if (!Files.isRegularFile(dir.resolve("platform.sql"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !settings.text("platform.jdbcUrl").matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/agent_studio_test[?]sslMode=REQUIRED"))
            throw problem("dev account 只支持 init-new 创建的本机 agent_studio_test 空库。");
        StudioIds.configure(settings.number("platform.node"));
        var config = DatabaseConfiguration.from(DevServices.database(settings));
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(2);
        try (var pool = new HikariDataSource(config)) {
            var schema = PlatformSchema.check(pool);
            try (var c = pool.getConnection(); var query = c.createStatement()) {
                if (!"agent_studio_test".equals(c.getCatalog())) throw problem("仅允许初始化本机测试库。");
                ModelEventShards.check(c);
                try (var existing = query.executeQuery("SELECT 1 FROM studio_iam_user_view LIMIT 1")) {
                    if (existing.next()) throw problem("该库已有用户，未修改任何账号。");
                }
            }
            var console = System.console();
            if (console == null) throw problem("请在本机交互式终端运行 dev account。");
            char[] input = console.readPassword("初始管理员密码 (12–128 位): ");
            if (input == null) throw problem("未提供密码，已取消。");
            try {
                if (input.length < 12 || input.length > 128) throw problem("管理员密码需为 12 到 128 位。");
                new Accounts(new Jdbc(pool, schema), false).bootstrap("19900000001", new String(input), "测试管理员");
            } finally {
                Arrays.fill(input, '\0');
            }
            System.out.println("已创建本地测试管理员 19900000001。");
        }
    }
}
