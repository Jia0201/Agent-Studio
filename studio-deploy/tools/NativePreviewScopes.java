import java.net.URI;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Set;

/** Emit only the native namespaces of active Agent owners in the Java platform preview. */
final class NativePreviewScopes {
    private static final String CATALOG = "agent_studio_test";
    private static final Set<String> OPTIONS = Set.of(
            "sslMode", "useSSL", "requireSSL", "verifyServerCertificate", "allowPublicKeyRetrieval",
            "useUnicode", "characterEncoding", "serverTimezone", "connectionTimeZone",
            "connectTimeout", "socketTimeout", "tcpKeepAlive", "useServerPrepStmts",
            "cachePrepStmts", "rewriteBatchedStatements", "allowMultiQueries");

    // Match OfficialServiceClient.scope() and WorkspacePrincipal. No identifiers leave MySQL.
    private static final String SCOPES = """
            SELECT DISTINCT CONCAT('studio-', LEFT(SHA2(CONCAT(
                a.tenant_id, '/', a.space_id, '/', a.created_by), 256), 48)) AS scope_hash
            FROM studio_agent_app a
            JOIN studio_agent_config c ON c.tenant_id=a.tenant_id AND c.space_id=a.space_id
                 AND c.agent_id=a.agent_id AND c.revision=a.current_revision
            JOIN studio_iam_user u ON u.user_id=a.created_by AND u.is_disabled=0
            JOIN studio_org_tenant t ON t.tenant_id=a.tenant_id AND t.is_enabled=1
            JOIN studio_org_space s ON s.tenant_id=a.tenant_id AND s.space_id=a.space_id AND s.is_enabled=1
            JOIN studio_org_tenant_member tm ON tm.tenant_id=a.tenant_id AND tm.user_id=a.created_by
                 AND tm.is_enabled=1
            JOIN studio_org_space_member sm ON sm.space_id=a.space_id AND sm.user_id=a.created_by
                 AND sm.is_enabled=1
            WHERE a.tenant_id REGEXP '^[A-Za-z0-9_-]{1,64}$'
              AND a.space_id REGEXP '^[A-Za-z0-9_-]{1,64}$'
              AND a.created_by REGEXP '^[A-Za-z0-9_-]{1,64}$'
            ORDER BY scope_hash
            """;

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }

    private static void validate(String url) {
        if (!url.startsWith("jdbc:mysql://")) throw new IllegalArgumentException();
        URI uri = URI.create(url.substring(5));
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || !("/" + CATALOG).equals(uri.getRawPath()))
            throw new IllegalArgumentException();
        if (uri.getRawQuery() == null) return;
        for (String option : uri.getRawQuery().split("&", -1)) {
            String[] pair = option.split("=", 2);
            if (pair.length != 2 || !OPTIONS.contains(pair[0])
                    || !pair[1].matches("(?:[A-Za-z0-9_./+:-]|%[0-9A-Fa-f]{2})+")
                    || pair[0].equals("allowMultiQueries") && !pair[1].equalsIgnoreCase("false"))
                throw new IllegalArgumentException();
        }
    }

    public static void main(String[] args) {
        var scopes = new ArrayList<String>();
        try {
            if (args.length != 0) throw new IllegalArgumentException();
            String url = required("STUDIO_MYSQL_URL");
            validate(url);
            DriverManager.setLoginTimeout(10);
            try (var db = DriverManager.getConnection(
                    url, required("STUDIO_MYSQL_USER"), required("STUDIO_MYSQL_PASSWORD"))) {
                db.setReadOnly(true);
                if (!db.isReadOnly() || !CATALOG.equals(db.getCatalog())
                        || !db.getMetaData().getDatabaseProductVersion().startsWith("8.0."))
                    throw new IllegalStateException();
                try (var statement = db.prepareStatement(SCOPES)) {
                    statement.setQueryTimeout(15);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            String hash = rows.getString(1);
                            if (hash == null || !hash.matches("studio-[a-f0-9]{48}"))
                                throw new IllegalStateException();
                            scopes.add(hash);
                        }
                    }
                }
            }
        } catch (Exception invalid) {
            // JDBC failures may contain connection or account details. Never emit partial output.
            System.err.println("Cannot read native preview scopes. Check the test endpoint and access.");
            System.exit(1);
            return;
        }
        scopes.forEach(System.out::println);
    }
}
