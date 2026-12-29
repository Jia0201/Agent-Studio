package io.agentstudio.mcp.storage;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.mcp.audit.OperationJournal;
import io.agentstudio.mcp.migration.McpMigration;
import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.gateway.ManagementBinding;
import io.agentstudio.mcp.identity.ResourceTestScope;
import io.agentstudio.mcp.protocol.McpFailure;
import io.modelcontextprotocol.spec.McpSchema;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class JdbcLedgerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;

    @Test void productionRejectsLegacyStorageAndCredentialUrlsBeforeConnecting() {
        assertNull(JdbcLedger.open(Map.of("STUDIO_ENV", "test")));
        assertThrows(IllegalArgumentException.class, () -> JdbcLedger.open(Map.of("STUDIO_ENV", "production")));
        assertThrows(IllegalStateException.class, () -> JdbcLedger.open(Map.of(
                "STUDIO_ENV", "production", "STUDIO_MCP_STORAGE_BACKEND", "mysql")));
        for (var url : List.of("jdbc:mysql://example.invalid:3306/studio_mcp_test?sslMode=VERIFY_IDENTITY&user=foo",
                "jdbc:mysql://example.invalid:3306/studio_mcp_test?password=anything",
                "jdbc:mysql://example.invalid:3306/studio_pi_test?sslMode=VERIFY_IDENTITY")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcLedger.connect(Map.of("STUDIO_MCP_JDBC_URL", url)));
        }
    }

    private JdbcLedger database() throws Exception {
        return new JdbcLedger(schema(), 12);
    }

    private JdbcDataSource schema() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mcp_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        for (String script : List.of("mcp-v1.sql", "mcp-rate-limit.sql")) {
            try (var source = getClass().getResourceAsStream("/db/" + script);
                    var c = ds.getConnection(); var statement = c.createStatement()) {
                var sql = new String(source.readAllBytes(), StandardCharsets.UTF_8)
                        .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin", "");
                for (String part : sql.split(";")) if (!part.isBlank()) statement.execute(part);
            }
        }
        return ds;
    }

    @Test void fileLimitsPersistAcrossInstancesShareOneBudgetAndMigrate() throws Exception {
        var path = Files.createDirectories(dir.resolve("operations"));
        var clock = Clock.fixed(Instant.ofEpochSecond(100), ZoneOffset.UTC);
        var limit = new GatewayRateLimit(null, path, clock);
        limit.configure(0, 50);
        var other = new GatewayRateLimit(null, path, clock);
        assertEquals(limit.current(), other.current());
        for (int i = 0; i < 50; i++) (i % 2 == 0 ? limit : other).acquire();
        assertEquals("MCP_RATE_LIMITED", assertThrows(McpFailure.class, other::acquire).code);
        other.configure(1, 45);
        assertThrows(McpFailure.class, limit::acquire);
        var later = new GatewayRateLimit(null, path, Clock.offset(clock, java.time.Duration.ofSeconds(1)));
        later.acquire();
        var store = database();
        McpMigration.apply(store, dir, McpMigration.inspect(dir).hash(), true);
        var migrated = new GatewayRateLimit(store, path, clock);
        assertEquals(later.current(), migrated.current());
    }

    @Test void invalidLegacyCountersNeverGrantOrResetTheBudget() throws Exception {
        var ds = schema();
        var limit = new GatewayRateLimit(new JdbcLedger(ds, 12), dir, Clock.systemUTC());
        try (var c = ds.getConnection(); var sql = c.createStatement()) {
            assertThrows(java.sql.SQLException.class,
                    () -> sql.executeUpdate("UPDATE mcp_rate_limit SET used_count = -1"));
            // Simulate an existing table created before the range checks were added.
            sql.execute("DROP TABLE mcp_rate_limit");
            sql.execute("CREATE TABLE mcp_rate_limit (id INT PRIMARY KEY, revision INT, "
                    + "requests_per_second INT, window_second BIGINT, used_count INT)");
            for (String row : List.of("1,0,50,-1,0", "1,0,50,0,-1", "1,0,50,0,1000001", "1,0,0,0,-1")) {
                sql.execute("DELETE FROM mcp_rate_limit");
                sql.execute("INSERT INTO mcp_rate_limit VALUES (" + row + ")");
                assertEquals("MCP_POLICY_UNAVAILABLE", assertThrows(McpFailure.class, limit::acquire).code);
                assertEquals("MCP_POLICY_UNAVAILABLE", assertThrows(McpFailure.class, limit::current).code);
                assertThrows(McpFailure.class, () -> limit.configure(0, 10));
            }
        }
    }

    @Test void databaseSharesOneRateAcrossIndependentGatewayPools() throws Exception {
        var ds = schema();
        var a = new GatewayRateLimit(new JdbcLedger(ds, 12), dir, Clock.systemUTC());
        var b = new GatewayRateLimit(new JdbcLedger(ds, 13), dir, Clock.systemUTC());
        assertEquals(0, a.current().requestsPerSecond());
        a.acquire();
        a.configure(0, 1);
        assertEquals(1, b.current().requestsPerSecond());
        assertEquals("MCP_RATE_LIMIT_CONFLICT", assertThrows(McpFailure.class, () -> b.configure(0, 5)).code);
        // A boundary between two calls may permit a second admission. Consecutive attempts
        // across two pools must nevertheless observe the shared counter.
        boolean rejected = false;
        for (int i = 0; i < 5 && !rejected; i++) {
            try {
                a.acquire();
                b.acquire();
            } catch (McpFailure failure) {
                assertEquals("MCP_RATE_LIMITED", failure.code);
                rejected = true;
            }
        }
        assertTrue(rejected);
        b.configure(1, 0);
        a.acquire();
        b.acquire();
    }

    private static McpSchema.CallToolResult success() {
        return McpSchema.CallToolResult.builder().addTextContent("ok").isError(false).build();
    }

    @Test void redactCredentialsBeforeReturningOrWritingReceipts() throws Exception {
        var store = database();
        var plan = McpMigration.inspect(dir);
        McpMigration.apply(store, dir, plan.hash(), true);
        String key = Gateway.hash("redact");
        var action = McpSchema.CallToolResult.builder()
                .addTextContent("{\"apiKey\":\"SYNTHETIC_KEY\",\"code\":0}")
                .addTextContent("Bearer SYNTHETIC_TOKEN").isError(false).build();
        for (var journal : List.of(new OperationJournal(dir.resolve("operations")),
                new OperationJournal(dir.resolve("operations"), store, "runtime"))) {
            var result = journal.execute(key, key, Map.of("arguments", Map.of("password", "SYNTHETIC_ARGUMENT")),
                    () -> {}, () -> action);
            assertFalse(JSON.writeValueAsString(result).contains("SYNTHETIC"));
            assertTrue(JSON.writeValueAsString(result).contains("REDACTED"));
            assertEquals(result, journal.replay(key, key));
        }
        assertFalse(Files.readString(dir.resolve("operations").resolve(key + ".json")).contains("SYNTHETIC"));
        assertFalse(store.read(true, "runtime", key).toString().contains("SYNTHETIC"));
    }

    @Test void migrateAndVerifyBothBindingAndReceiptKinds() throws Exception {
        var runtime = new Gateway.Scope("t", "w", "app");
        var test = new ResourceTestScope("t", "w", "u", "r", "1", "management-test");
        var catalog = new Gateway.Catalog(List.of(), Gateway.hash(List.of()));
        var uri = URI.create("https://example.invalid/mcp");
        var binding = new Gateway.Binding(runtime, "orders", "1", uri, null, catalog, Set.of("get"));
        var management = new ManagementBinding(test, uri, catalog, Set.of("get"), null);
        String bindingKey = Gateway.hash(List.of(runtime, "orders", "1"));
        Files.write(dir.resolve("binding-" + bindingKey + ".json"), JSON.writeValueAsBytes(binding));
        Path sub = Files.createDirectories(dir.resolve("management-tests").resolve(Gateway.hash(test)));
        Files.write(sub.resolve("binding.json"), JSON.writeValueAsBytes(management));
        var historical = new OperationJournal(dir.resolve("operations"));
        String key = Gateway.hash("old"), fingerprint = Gateway.hash("input");
        historical.execute(key, fingerprint, JdbcLedgerTest::success);
        String pending = Gateway.hash("pending");
        assertThrows(McpFailure.class, () -> historical.execute(pending, fingerprint, () -> {
            throw new IllegalStateException();
        }));
        var prior = new OperationJournal(sub.resolve("operations"));
        prior.execute(key, fingerprint, Map.of("scope", test, "operationId", "old",
                "arguments", Map.of("token", "secret-value", "items", List.of(0,false,""),
                        "amount", new java.math.BigDecimal("1.2345678901234567890123456789"))),
                () -> {}, JdbcLedgerTest::success);
        Files.writeString(sub.resolve("index"), key + "\n");
        var plan = McpMigration.inspect(dir);
        assertEquals(2, plan.bindings());
        assertEquals(3, plan.receipts());
        var store = database();
        assertThrows(McpFailure.class, () -> store.verify(plan.hash()));
        assertThrows(IllegalArgumentException.class, () -> McpMigration.apply(store, dir, "wrong", false));
        McpMigration.apply(store, dir, plan.hash(), false);
        store.verify(plan.hash());
        assertThrows(McpFailure.class, () -> store.verify("a".repeat(64)));
        assertThrows(McpFailure.class, () -> McpMigration.apply(store, dir, plan.hash(), false));
        assertEquals(binding, JSON.treeToValue(store.read(false, "runtime", bindingKey), Gateway.Binding.class));
        assertEquals(management, JSON.treeToValue(store.read(false, "management", Gateway.hash(test)), ManagementBinding.class));
        assertFalse(store.bind("runtime", bindingKey, binding));
        var target = new OperationJournal(dir.resolve("no-new-files"), store, "runtime");
        assertEquals(success(), target.execute(key, fingerprint, () -> fail("replayed")));
        assertEquals("TOOL_RESULT_UNKNOWN", assertThrows(McpFailure.class, () ->
                target.execute(pending, fingerprint, () -> fail("unknown replayed"))).code);
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(McpFailure.class, () ->
                target.execute(key, Gateway.hash("changed"), () -> fail("replayed"))).code);
        assertEquals(List.of(key), store.page(Gateway.hash(test), 0, 50));
        var row = store.read(true, Gateway.hash(test), key);
        assertFalse(row.toString().contains("secret-value"));
        assertEquals(JSON.readTree("[0,false,\"\"]"), row.at("/arguments/items"));
        assertEquals("1.2345678901234567890123456789", row.at("/arguments/amount").asText());
        assertNull(store.read(true, Gateway.hash("other"), key));
        assertFalse(Files.exists(dir.resolve("no-new-files")));
        assertEquals(plan, McpMigration.inspect(dir));
    }

    @Test void concurrentJournalReservesBeforeCallingAndNeverReplaysUnknown() throws Exception {
        var store = database();
        var plan = McpMigration.inspect(dir);
        assertThrows(IllegalArgumentException.class, () -> McpMigration.apply(store, dir, plan.hash(), false));
        McpMigration.apply(store, dir, plan.hash(), true);
        var journal = new OperationJournal(dir.resolve("not-used"), store, "runtime");
        String key = Gateway.hash("k"), hash = Gateway.hash("f");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var count = new AtomicInteger();
        var thread = Executors.newSingleThreadExecutor();
        try {
            var response = thread.submit(() -> journal.execute(key, hash, () -> {
                count.incrementAndGet();
                entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException interruption) { throw new RuntimeException(interruption); }
                return success();
            }));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals("TOOL_RESULT_UNKNOWN", assertThrows(McpFailure.class,
                    () -> journal.execute(key, hash, () -> fail("duplicate"))).code);
            release.countDown();
            assertEquals(success(), response.get(10, TimeUnit.SECONDS));
            assertEquals(success(), journal.replay(key, hash));
            assertEquals(1, count.get());
        } finally {
            release.countDown();
            thread.shutdownNow();
        }
    }
}
