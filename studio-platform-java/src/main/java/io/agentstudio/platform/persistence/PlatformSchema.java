package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;

import javax.sql.DataSource;

/** Never infer cutover from the presence of some new tables. No DDL at runtime. */
public enum PlatformSchema {
    CURRENT,
    LEGACY_SKILL_COLUMN;

    public static final String VERIFIED_VERSION = "platform-relational";

    public static PlatformSchema check(DataSource pool) throws Exception {
        try (var c = pool.getConnection()) {
            var tables = rows(c, """
                    SELECT table_name,table_type FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND table_name IN
                    ('studio_iam_user_view','studio_builder_session_view','studio_builder_operation_view',
                     'studio_builder_preference_view','studio_user_model_default_view','studio_schema_check',
                     'studio_experience_preview_access','studio_experience_binding')
                    """);
            if (tables.size() != 8 || tables.stream().anyMatch(row ->
                    !(text(row, "table_name").endsWith("_view") ? "VIEW" : "BASE TABLE")
                            .equals(text(row, "table_type")))
                    || one(c, "SELECT id FROM studio_schema_check WHERE schema_code=?",
                            VERIFIED_VERSION) == null)
                throw new IllegalStateException("Platform schema incomplete or not verified");
            try (var query = c.prepareStatement(
                    "SELECT s.revision" + AgentStrategy.COLUMNS
                            + " FROM studio_agent_strategy s LIMIT 0")) {
                query.executeQuery().close();
            } catch (java.sql.SQLException unavailable) {
                throw new IllegalStateException("Agent strategy schema is unavailable", unavailable);
            }
            try (var query = c.prepareStatement(
                    "SELECT api_key_requests_per_second FROM studio_res_item_view LIMIT 0")) {
                query.executeQuery().close();
            } catch (java.sql.SQLException unavailable) {
                throw new IllegalStateException(
                        "Missing API key rate column. Apply db/platform/upgrade-agent-key-limit.sql", unavailable);
            }
            // Detect the write constraint once per pool. Fresh and expanded schemas omit the column.
            return one(c, """
                    SELECT column_name FROM information_schema.columns
                    WHERE table_schema=DATABASE() AND table_name='studio_skill_detail'
                      AND column_name='skill_type' AND is_nullable='NO'
                    """) == null ? CURRENT : LEGACY_SKILL_COLUMN;
        }
    }

    public void createAccount(
            Connection c,
            String id,
            String phone,
            String hash,
            String displayName,
            boolean admin,
            long now)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_iam_user"
                        + " (user_id,display_name,is_disabled,is_platform_admin,created_at) VALUES"
                        + " (?,?,0,?,?)",
                id,
                displayName,
                admin,
                now);
        update(
                c,
                "INSERT INTO studio_iam_identity (user_id,identity_type,identifier) VALUES"
                        + " (?,'phone',?)",
                id,
                phone);
        update(
                c,
                "INSERT INTO studio_auth_credential (user_id,credential_type,password_hash) VALUES"
                        + " (?,'password',?)",
                id,
                hash);
    }
}
