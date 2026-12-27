package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import org.h2.jdbcx.JdbcDataSource;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/** Separate process for LocalPythonGatewayIT only. No production database, cache or credentials. */
public final class LocalScriptGateway {
    private LocalScriptGateway() {}

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        var env = System.getenv();
        String endpoint = env.get("STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT");
        if (!"test".equals(env.get("STUDIO_ENV")) || !endpoint.matches("http://127[.]0[.]0[.]1:[0-9]+/v1")
                || !"execution".equals(SessionNode.mode(env))) throw new IllegalArgumentException();
        var node = new SessionNode(env, host);
        var approved = Set.of(endpoint);
        var pins = new PinnedModelResolver(approved, env::get);
        var grants = new SessionPermissions(pins, new StudioMcpToolClient(endpoint.substring(0, endpoint.length() - 3)), approved, node);
        var kinds = EnumSet.of(RuntimeKind.AGENTSCOPE, RuntimeKind.PI, RuntimeKind.GOOGLE_ADK);
        var engines = new ArrayList<AgentRuntimeEngine>();
        for (var kind : kinds) {
            var pi = kind == RuntimeKind.PI ? Objects.requireNonNull(PiNativeWorker.configured(env)) : null;
            engines.add(new IsolatedRuntimeEngine(kind, node, grants, pi, true));
        }
        // Exercise the durable journal and debug admission checks with an isolated in-memory database.
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:script_gateway;MODE=MySQL");
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        try (var keep = db.getConnection(); var statement = keep.createStatement();
                var schema = LocalScriptGateway.class.getResourceAsStream("/db/runtime/schema.sql")) {
            String ddl = new String(schema.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin", "");
            for (String sql : ddl.split(";")) if (!sql.isBlank()) statement.execute(sql);
            var storage = new GatewayPersistence(new RuntimeJournal(db, key, 1), null, null);
            var registry = new RuntimeRegistry(RuntimeKind.AGENTSCOPE, kinds, engines, storage);
            try (var gateway = new MultiRuntimeHttpServer(host, 0, registry,
                    RuntimeAccess.load(host, env), new GatewayPolicy(approved))) {
                gateway.start();
                System.out.println("test_script_gateway_ready host=" + host + " port=" + gateway.port());
                System.in.read();
            }
        }
    }
}
