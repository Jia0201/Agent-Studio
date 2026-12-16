package io.agentstudio.agent.runtime.pi;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.pi.PiDatabase.Owner;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class PiDatabaseTest {
    private static final Owner OWNER = new Owner("pi_session_1", "tenant", "space", "agent");
    @TempDir Path dir;

    @Test void productionRejectsLegacyStorageAndCredentialUrlsBeforeConnecting() {
        assertNull(PiDatabase.open(Map.of("STUDIO_ENV", "development")));
        assertThrows(IllegalArgumentException.class, () -> PiDatabase.open(Map.of("STUDIO_ENV", "production")));
        assertThrows(IllegalStateException.class, () -> PiDatabase.open(Map.of(
                "STUDIO_ENV", "production", "STUDIO_PI_STORAGE_BACKEND", "mysql")));
        for (var url : List.of("jdbc:mysql://example.invalid:3306/studio_pi_test?sslMode=VERIFY_IDENTITY&user=foo",
                "jdbc:mysql://example.invalid:3306/studio_pi_test?password=anything",
                "jdbc:mysql://example.invalid:3306/studio_mcp_test?sslMode=VERIFY_IDENTITY")) {
            assertThrows(IllegalArgumentException.class, () -> PiDatabase.connect(Map.of("STUDIO_PI_JDBC_URL", url)));
        }
    }

    private PiDatabase database() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:pi_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var source = getClass().getResourceAsStream("/db/pi-v1.sql");
                var c = ds.getConnection(); var statement = c.createStatement()) {
            var sql = new String(source.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin", "");
            for (String part : sql.split(";")) if (!part.isBlank()) statement.execute(part);
        }
        return new PiDatabase(ds, 17);
    }

    @Test void branchMigrationAndOwnerChecks() throws Exception {
        var db = database();
        var old = new PiSessionTree(OWNER.session(), dir);
        var input = old.append("user", "问题", null, null, List.of());
        var call = old.append("assistant", null, null, null, List.of(
                new ToolCall("id", "read", "{ \"args\": [false, null, {}, [], 0, \"\", 1.0000000000000000001] }")));
        old.append("tool", "output", "id", "read", List.of());
        old.branchTo(input.id());
        old.append("assistant", "other", null, null, List.of());
        assertThrows(IllegalArgumentException.class, () -> PiMigration.inspect(dir));
        Files.writeString(dir.resolve("owners.tsv"), "pi_session_1\ttenant\tspace\tagent\n");
        var plan = PiMigration.inspect(dir);
        assertEquals(4, plan.entries());
        assertThrows(IllegalStateException.class, () -> db.verify(plan.hash()));
        assertThrows(IllegalArgumentException.class, () -> PiMigration.apply(db, dir, plan.hash(), true));
        PiMigration.apply(db, dir, plan.hash(), false);
        assertThrows(IllegalStateException.class, () -> PiMigration.apply(db, dir, plan.hash(), false));
        assertThrows(IllegalStateException.class, () -> db.verify("0".repeat(64)));
        for (var bad : List.of(new Owner(OWNER.session(), "other", "space", "agent"),
                new Owner(OWNER.session(), "tenant", "other", "agent"),
                new Owner(OWNER.session(), "tenant", "space", "other"))) {
            assertThrows(IllegalStateException.class, () -> new PiSessionTree(db, bad, false));
        }
        var saved = new PiSessionTree(db, OWNER, false);
        assertEquals(old.activeBranchMessages(), saved.activeBranchMessages());
        saved.branchTo(call.id());
        var reopened = new PiSessionTree(db, OWNER, false);
        assertEquals(2, reopened.activeBranchMessages().size());
        assertEquals("{\"args\":[false,null,{},[],0,\"\",1.0000000000000000001]}",
                reopened.activeBranchMessages().get(1).toolCalls().get(0).argumentsJson());
        reopened.append("tool", "new", "id", "read", List.of());
        assertThrows(IllegalStateException.class, () -> saved.append("user", "stale", null, null, List.of()));
        assertEquals(4, saved.size());
        assertEquals(5, new PiSessionTree(db, OWNER, false).size());
        assertEquals(plan, PiMigration.inspect(dir));
    }

    @Test void emptyTargetNeedsExplicitAuthorizationAndSqlWriteIsAtomic() throws Exception {
        var db = database();
        var plan = PiMigration.inspect(dir);
        assertThrows(IllegalArgumentException.class, () -> PiMigration.apply(db, dir, plan.hash(), false));
        assertThrows(IllegalArgumentException.class, () -> PiDatabase.open(Map.of("STUDIO_PI_MIGRATION_SHA256", plan.hash())));
        PiMigration.apply(db, dir, plan.hash(), true);
        var tree = new PiSessionTree(db, OWNER, true);
        assertThrows(IllegalStateException.class, () -> tree.append("assistant", "", null, null,
                List.of(new ToolCall("id", "read", "{invalid"))));
        assertNull(tree.leafId());
        assertEquals(0, new PiSessionTree(db, OWNER, false).size());
        assertThrows(IllegalStateException.class, () -> new PiSessionTree(db, OWNER, true));
    }
}
