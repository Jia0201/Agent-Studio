import java.sql.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Explicit one-shot initializer for the two approved, empty test databases only. */
class InitializeTestDatabases {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Supply repository root");
        Path root = Path.of(args[0]).toRealPath();
        Path runtime = root.resolve(".local/v2-runtime");
        if (Files.exists(runtime.resolve("connections.json"))) throw new IllegalStateException("Runtime configuration already exists; refusing overwrite");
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
        String mysqlBase = "jdbc:mysql://101.34.254.248:51089/?connectTimeout=5000&socketTimeout=10000&characterEncoding=UTF-8&connectionTimeZone=Asia/Shanghai";
        String postgresBase = "jdbc:postgresql://101.34.254.248:25433/postgres?connectTimeout=5&socketTimeout=10";
        DriverManager.setLoginTimeout(5);
        try (var mysql = DriverManager.getConnection(mysqlBase,"root",mysqlPassword);
             var postgres = DriverManager.getConnection(postgresBase,"postgres",postgresPassword)) {
            try (var s = mysql.prepareStatement("SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME=?")) {
                s.setString(1,"agent_studio_v2_test"); try (var rows = s.executeQuery()) { if (rows.next()) throw new IllegalStateException("MySQL test database already exists; no changes made"); }
            }
            try (var s = postgres.prepareStatement("SELECT datname FROM pg_database WHERE datname=?")) {
                s.setString(1,"agent_studio_v2_test"); try (var rows = s.executeQuery()) { if (rows.next()) throw new IllegalStateException("PostgreSQL test database already exists; no changes made"); }
            }
            try (var s = mysql.createStatement()) { s.execute("CREATE DATABASE agent_studio_v2_test CHARACTER SET utf8mb4 COLLATE utf8mb4_bin"); }
            System.out.println("Created isolated MySQL test database");
            try (var s = postgres.createStatement()) { s.execute("CREATE DATABASE agent_studio_v2_test"); }
            System.out.println("Created isolated PostgreSQL test database");
        }
        String mysqlUrl = mysqlBase.replace("/?","/agent_studio_v2_test?");
        String pgUrl = postgresBase.replace("/postgres?","/agent_studio_v2_test?");
        try (var mysql = DriverManager.getConnection(mysqlUrl,"root",mysqlPassword); var s = mysql.createStatement()) {
            for (String sql : Files.readString(root.resolve("studio-platform-java/src/main/resources/db/V001__configuration.sql")).split(";")) if (!sql.isBlank()) s.execute(sql);
            System.out.println("Initialized platform configuration tables (3)");
        }
        try (var postgres = DriverManager.getConnection(pgUrl,"postgres",postgresPassword); var s = postgres.createStatement()) {
            for (String schema : List.of("cp","rt","dp")) s.execute("CREATE SCHEMA " + schema);
            System.out.println("Initialized official Service schema namespaces (3); official table migration still pending");
        }
        Files.createDirectories(runtime, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path config = runtime.resolve("connections.json");
        Files.createFile(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        new ObjectMapper().writeValue(config.toFile(), Map.of("mysqlUrl",mysqlUrl,"mysqlUser","root","mysqlPassword",mysqlPassword,"postgresUrl",pgUrl,"postgresUser","postgres","postgresPassword",postgresPassword));
        System.out.println("Saved protected local runtime configuration; credentials omitted from output");
    }
}
