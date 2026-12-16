import java.sql.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Fresh local preview only. Never migrate or reuse any existing schema. */
class InitializeTestDatabases {
    private static String endpoint(String service) {
        String host = System.getenv("STUDIO_TEST_" + service + "_HOST");
        int port = Integer.parseInt(System.getenv("STUDIO_TEST_" + service + "_PORT"));
        if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}") || port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid isolated test endpoint");
        return host + ":" + port;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Supply repository root");
        Path root = Path.of(args[0]).toRealPath();
        Path runtime = root.resolve(".local/v2-runtime");
        if (Files.exists(runtime.resolve("connections.json"))) throw new IllegalStateException("Runtime configuration already exists; refusing overwrite");
        var jar = root.resolve("studio-platform-java/target/studio-platform-java-0.1.0.jar");
        if (!Files.isRegularFile(jar)) throw new IllegalStateException("Build the platform first");
        var generator = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-jar", jar.toString(), "schema-ddl", "agent_studio_test")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String ddl = new String(generator.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (generator.waitFor() != 0 || !ddl.startsWith("CREATE DATABASE agent_studio_test ")
                || !ddl.contains("INSERT INTO studio_schema_check"))
            throw new IllegalStateException("Cannot obtain platform baseline");
        var console = System.console();
        if (console == null) throw new IllegalStateException("Interactive terminal required; passwords must not be command arguments");
        // Explicit TTY echo control also works with the PTY used by desktop tooling.
        // Console.readPassword alone did not suppress PTY echo during the first validation.
        String mysqlPassword, postgresPassword;
        if (new ProcessBuilder("stty","-echo").inheritIO().start().waitFor() != 0) throw new IllegalStateException("Cannot disable terminal echo");
        try {
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            System.out.print("MySQL test administrator password (terminal echo disabled): "); System.out.flush(); mysqlPassword = input.readLine();
            System.out.print("\nPostgreSQL test administrator password (terminal echo disabled): "); System.out.flush(); postgresPassword = input.readLine();
            System.out.println();
        } finally { new ProcessBuilder("stty","echo").inheritIO().start().waitFor(); }
        String mysqlBase = "jdbc:mysql://" + endpoint("MYSQL")
                + "/?sslMode=VERIFY_IDENTITY&connectTimeout=5000&socketTimeout=10000&characterEncoding=UTF-8&connectionTimeZone=Asia/Shanghai";
        String postgresBase = "jdbc:postgresql://" + endpoint("POSTGRES")
                + "/postgres?sslmode=verify-full&connectTimeout=5&socketTimeout=10";
        DriverManager.setLoginTimeout(5);
        try (var mysql = DriverManager.getConnection(mysqlBase,"root",mysqlPassword);
             var postgres = DriverManager.getConnection(postgresBase,"postgres",postgresPassword)) {
            if (!mysql.getMetaData().getDatabaseProductVersion().startsWith("8.0."))
                throw new IllegalStateException("MySQL 8.0 required");
            try (var s = mysql.createStatement();
                    var rows = s.executeQuery("SELECT 1 FROM information_schema.schemata WHERE schema_name IN "
                            + "('agent_studio_test','agent_studio_test_evt0','agent_studio_test_evt1')")) {
                if (rows.next()) throw new IllegalStateException("MySQL catalog exists; refusing overwrite");
            }
            try (var s = postgres.prepareStatement("SELECT datname FROM pg_database WHERE datname=?")) {
                s.setString(1,"agent_studio_v2_test"); try (var rows = s.executeQuery()) { if (rows.next()) throw new IllegalStateException("PostgreSQL test database already exists; no changes made"); }
            }
            try (var s = mysql.createStatement()) {
                for (String sql : ddl.split(";")) if (!sql.isBlank()) s.execute(sql);
            }
            System.out.println("Created platform and model event schemas from the platform JAR");
            try (var s = postgres.createStatement()) { s.execute("CREATE DATABASE agent_studio_v2_test"); }
            System.out.println("Created isolated PostgreSQL test database");
        }
        String mysqlUrl = mysqlBase.replace("/?","/agent_studio_test?");
        String pgUrl = postgresBase.replace("/postgres?","/agent_studio_v2_test?");
        try (var postgres = DriverManager.getConnection(pgUrl,"postgres",postgresPassword); var s = postgres.createStatement()) {
            for (String schema : List.of("cp","rt","dp")) s.execute("CREATE SCHEMA " + schema);
            System.out.println("Initialized official Service schema namespaces (3); official table migration still pending");
        }
        Files.createDirectories(runtime, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path config = runtime.resolve("connections.json");
        Files.createFile(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        new ObjectMapper().writeValue(config.toFile(), Map.of("mysqlUrl",mysqlUrl,"postgresUrl",pgUrl));
        System.out.println("Saved endpoint metadata only. Supply application credentials separately.");
    }
}
