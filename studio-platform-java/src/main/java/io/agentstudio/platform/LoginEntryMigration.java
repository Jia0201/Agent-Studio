package io.agentstudio.platform;

/** Emits the optional MySQL migration on stdout; never opens a database connection. */
public final class LoginEntryMigration {
    public static void main(String[] args) {
        String session = Accounts.SESSION_CONTEXT
                .replace("ls.token_hash=?", "ls.token_hash=p_token")
                .replace("ls.expires_at>?", "ls.expires_at>p_now")
                .replace("ls.last_seen>?", "ls.last_seen>p_now-" + Accounts.SESSION_IDLE_MS);
        if (session.contains("?")) throw new IllegalStateException("Session parameter mismatch");
        System.out.print("""
                CREATE PROCEDURE studio_v2_login_finish_entry_v1(
                  IN p_user VARCHAR(64), IN p_hash VARCHAR(512), IN p_token CHAR(64),
                  IN p_old CHAR(64), IN p_now BIGINT)
                SQL SECURITY INVOKER
                BEGIN
                  CALL studio_v2_login_finish_v1(p_user,p_hash,p_token,p_old,p_now);
                  BEGIN
                    DECLARE CONTINUE HANDLER FOR SQLEXCEPTION SELECT NULL AS entry_unavailable;
                """ + ResourceEntry.query(session) + ";\n  END;\nEND");
    }
}
