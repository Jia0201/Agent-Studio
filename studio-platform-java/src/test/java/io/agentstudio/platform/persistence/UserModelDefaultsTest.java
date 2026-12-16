package io.agentstudio.platform.persistence;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

class UserModelDefaultsTest {
    private static final WorkspacePrincipal OWNER = new WorkspacePrincipal("org", "space", "owner");
    private static final String FIRST = "12345678-1234-4234-8234-123456789abc";
    private static final String SECOND = "12345678-1234-4234-8234-123456789def";

    private static Jdbc database() {
        var source = new JdbcDataSource();
        source.setURL(
                "jdbc:h2:mem:"
                        + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return new Jdbc(source);
    }

    private static String resource(String path) throws Exception {
        try (var in = ProjectionFixture.class.getResourceAsStream("/db/" + path)) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void install(Jdbc db) throws Exception {
        try (var c = db.connection()) {
            ProjectionFixture.install(c);
        }
    }

    @Test
    void selectionPersistsAndClearOnlyAffectsCurrentMember() throws Exception {
        var db = database();
        install(db);
        var prefs = new UserModelDefaults(db);
        assertNull(prefs.get(OWNER));
        prefs.set(OWNER, FIRST);
        assertEquals(FIRST, new UserModelDefaults(db).get(OWNER));
        prefs.set(OWNER, FIRST);
        prefs.set(OWNER, SECOND);
        assertEquals(SECOND, prefs.get(OWNER));
        var others =
                List.of(
                        new WorkspacePrincipal("other", "space", "owner"),
                        new WorkspacePrincipal("org", "other", "owner"),
                        new WorkspacePrincipal("org", "space", "other"));
        for (var p : others) {
            assertNull(prefs.get(p));
            prefs.set(p, FIRST);
        }
        try (var c = db.connection()) {
            var rows = Jdbc.rows(c, "SELECT * FROM studio_user_model_default_view");
            assertEquals(4, rows.size());
            assertTrue(rows.stream().allMatch(row -> Jdbc.number(row, "updated_at") > 0));
            assertTrue(rows.stream().allMatch(row -> Jdbc.number(row, "studio_row_id") > 0));
        }
        prefs.set(OWNER, null);
        prefs.set(OWNER, null);
        assertNull(prefs.get(OWNER));
        for (var p : others) assertEquals(FIRST, prefs.get(p));
    }

    @Test
    void optionalMigrationIsReadCompatibleAndNeverSilentlyDropsWrites()
            throws Exception {
        var db = database();
        var prefs = new UserModelDefaults(db);
        assertNull(prefs.get(OWNER));
        for (String deployment : new String[] {FIRST, null}) {
            var failure = assertThrows(Failure.class, () -> prefs.set(OWNER, deployment));
            assertEquals(503, failure.status);
            assertEquals("MODEL_DEFAULT_SCHEMA_REQUIRED", failure.getMessage());
        }
        install(db);
        prefs.set(OWNER, SECOND);
        assertEquals(SECOND, prefs.get(OWNER));
    }

    @Test
    void invalidIdentifiersCannotOverwriteTheSelectedModel() throws Exception {
        var db = database();
        install(db);
        var prefs = new UserModelDefaults(db);
        prefs.set(OWNER, FIRST);
        for (String invalid : List.of("", "model-alias", "1-2-3-4-5", SECOND.toUpperCase())) {
            var failure = assertThrows(Failure.class, () -> prefs.set(OWNER, invalid));
            assertEquals(400, failure.status);
        }
        assertEquals(FIRST, prefs.get(OWNER));
    }

    @Test
    void anIncompatibleTableIsNotTreatedAsAMissingPreference() throws Exception {
        var db = database();
        try (var c = db.connection();
                var statement = c.createStatement()) {
            statement.execute("CREATE TABLE studio_user_model_default_view (unexpected INT)");
        }
        var prefs = new UserModelDefaults(db);
        assertThrows(SQLException.class, () -> prefs.get(OWNER));
        assertThrows(SQLException.class, () -> prefs.set(OWNER, FIRST));
        assertThrows(SQLException.class, () -> prefs.set(OWNER, null));
    }

    @Test
    void mappingMatchesPublishedColumnsAndView() throws Exception {
        var db = database();
        install(db);
        var ddl = resource("platform/user-model-defaults.sql");
        assertTrue(ddl.contains("UNIQUE KEY uk_user_model_default (tenant_id,space_id,user_id)"));
        try (var c = db.connection()) {
            var columns = Jdbc.rows(c, "SELECT column_name FROM information_schema.columns"
                    + " WHERE table_name=? ORDER BY ordinal_position", "studio_user_model_default_view")
                    .stream().map(row -> Jdbc.text(row, "column_name")).toList();
            assertEquals(List.of("studio_row_id", "tenant_id", "space_id", "user_id",
                    "deployment_id", "updated_at", "create_time", "update_time"), columns);
        }
    }
}
