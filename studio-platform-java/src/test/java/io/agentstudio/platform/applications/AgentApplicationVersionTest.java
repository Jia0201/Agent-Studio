package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

class AgentApplicationVersionTest {
    private static Accounts.Actor actor(String tenant, String space, String user) {
        return new Accounts.Actor(user, space, tenant, "admin", "admin", true, "", "", "", "");
    }

    @Test
    void runResolvesOnlyTheScopedPresentationVersionAcrossRevisions() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL");
        var db = new Jdbc(source);
        var api =
                new AgentApplicationsApi(
                        new ConfigurationStore(source, db.schema),
                        new Resources(db, new byte[32], Set.of()),
                        null);
        var owner = actor("tenant", "space", "owner");
        String first = id(), second = id(), unrelated = id();
        try (var keep = db.connection()) {
            ProjectionFixture.install(keep);
            keep.setAutoCommit(false);
            update(
                    keep,
                    "INSERT INTO studio_agent_app"
                            + " (tenant_id,space_id,agent_id,current_revision,created_by)"
                            + " VALUES ('tenant','space','app',2,'owner')");
            for (var version : List.of(first, second)) {
                String definition =
                        json(
                                Map.of(
                                        "presentation",
                                        Map.of("versionId", version),
                                        "metadata",
                                        Map.of("presentation", Map.of("versionId", unrelated))));
                update(
                        keep,
                        "INSERT INTO studio_agent_config"
                                + " (tenant_id,space_id,agent_id,revision,definition_root_id,"
                                + "content_digest,created_at,created_by)"
                                + " VALUES ('tenant','space','app',?,?,?,'sample','owner')",
                        version.equals(first) ? 1 : 2,
                        document(keep, definition),
                        ConfigurationStore.hash(definition));
            }
            keep.commit();
            assertEquals(1, api.version(owner, first).path("revision").asInt());
            assertEquals(2, api.version(owner, second).path("revision").asInt());
            notFound(api, owner, unrelated);
            notFound(api, actor("other", "space", "owner"), first);
            notFound(api, actor("tenant", "other", "owner"), first);
            notFound(api, actor("tenant", "space", "other"), first);
        }
    }

    private static void notFound(AgentApplicationsApi api, Accounts.Actor actor, String version) {
        var error =
                assertThrows(ConfigurationStore.Failure.class, () -> api.version(actor, version));
        assertEquals(404, error.status);
        assertEquals("AGENT_VERSION_NOT_FOUND", error.getMessage());
    }
}
