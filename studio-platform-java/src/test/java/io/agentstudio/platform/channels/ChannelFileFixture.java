package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Attach synthetic, encrypted content to an existing consumer's isolated H2 session. */
final class ChannelFileFixture {
    private ChannelFileFixture() {}

    // The send fixture speaks the old native protocol. The download fixture represents a
    // persisted execution-mode session and must verify it without contacting any runtime.
    static ExecutionLinks downloads(Resources resources, ConfigurationStore store) {
        var origin = URI.create("http://127.0.0.1:1");
        var gateway = new OfficialServiceClient(origin, "test",
                ConfigurationStore.JSON.createArrayNode(), 1, new ServiceOrigins(Map.of()))
                .runtime(origin, UUID.randomUUID().toString()).eventPort(1);
        return new ExecutionLinks(resources.db.source, store,
                new DefinitionCompiler(ConfigurationStore.JSON.createObjectNode(), resources), gateway);
    }

    static String attach(Resources resources, ExecutionLinks links, WorkspacePrincipal principal,
            String session, String run) throws Exception {
        String runtime = "exec_" + UUID.randomUUID().toString().replace("-", "");
        int count = resources.db.tx(c -> update(c, """
                UPDATE studio_agent_session_view SET official_session_id=?, official_runtime_session_id=?
                 WHERE session_id=? AND tenant_id=? AND workspace_id=? AND user_id=?
                """, runtime, runtime, session, principal.tenantId(), principal.workspaceId(), principal.userId()));
        assertEquals(1, count);
        var blobs = new HashMap<String, byte[]>();
        var files = new SessionFiles(resources, new SkillPackagesApi.Blobs() {
            public void put(String key, byte[] bytes) { blobs.put(key, bytes); }
            public byte[] get(String key) { return blobs.get(key); }
        }, true);
        links.sessionFiles(files);
        var input = ConfigurationStore.JSON.createArrayNode();
        input.addObject().put("name", "报告.txt").put("contentBase64", "YWJj");
        var saved = files.begin(principal, runtime, run, SessionFiles.validate(input));
        return "/" + session + "/" + run + "/" + saved.at("/0/id").textValue();
    }
}
