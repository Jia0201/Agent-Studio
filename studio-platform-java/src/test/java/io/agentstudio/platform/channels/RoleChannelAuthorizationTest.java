package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.node;
import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Access checks run against H2 with no runtime or model client. */
class RoleChannelAuthorizationTest {
    private final AgentApplicationsApiTest f = new AgentApplicationsApiTest();
    private AgentPublications publications;
    private ExecutionLinks links;
    private String app, release, hash;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        links = new ExecutionLinks(f.db.source, f.store, null, null);
        publications = new AgentPublications(f.store, f.resources, (p, saved) -> AgentPublicationsTest.receipt(saved));
        var saved = f.store.save(f.actor.principal(), null, null, "first", AgentPublicationsTest.definition("First"));
        app = saved.path("id").asText();
        hash = saved.path("contentSha256").asText();
        release = publications.publish(f.actor, app,
                node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)), "release")
                .at("/deployment/releaseId").asText();
    }

    private String session(WorkspacePrincipal owner, String origin) throws Exception {
        String id = UUID.randomUUID().toString();
        f.db.tx(c -> {
            update(c, """
                    INSERT INTO studio_agent_session_view
                        (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,
                         engine,created_at,official_session_id,official_runtime_session_id)
                    VALUES (?,?,?,?,?,1,'agentscope-service-java-2.0.5',?,?,?)
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), id, app,
                    "2026-11-02T00:00:00Z", "official-" + id, "runtime-" + id);
            if (origin != null) update(c, """
                    INSERT INTO studio_agent_delivery_view
                        (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                    VALUES (?,?,?,?,?,?,'acknowledged',NULL)
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), id,
                    origin, ConfigurationStore.hash(origin));
            return null;
        });
        return id;
    }

    @Test
    void pinnedConsumerCannotAdoptDebugOrPlazaSessionsOrAnotherUsersSession() throws Exception {
        var owner = f.actor.principal();
        var consumer = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        var grant = new GrantedExperienceExecution.Grant(owner, app, 1, hash, release, null);
        var granted = new GrantedExperienceExecution(f.store, links);
        String id = session(consumer, null);
        assertEquals(id, granted.session(grant, consumer, id).path("sessionId").asText());
        for (var other : new String[] {session(consumer, "origin:debug"),
                session(consumer, "origin:plaza:" + release), session(owner, null)})
            assertEquals(404, assertThrows(Failure.class, () -> granted.session(grant, consumer, other)).status);
    }

    @Test
    void aRoleIndexAloneNeverAuthorizesFollowingAnUnrelatedConfiguration() throws Exception {
        var actor = f.actor;
        var published = new PublishedExecution(f.store, f.resources, links, publications);
        var id = session(actor.principal(), null);
        f.store.save(actor.principal(), app, 1L, "next", AgentPublicationsTest.definition("Second"));
        publications.publish(actor, app, node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1)), "next-release");
        f.db.tx(c -> update(c, """
                INSERT INTO studio_agent_binding
                    (tenant_id,space_id,agent_id,revision,member_key,binding_type,resource_id,resource_revision,ordinal_no)
                VALUES (?,?,?,2,'main','decision_model',?,'1',0)
                """, actor.tenantId(), actor.spaceId(), app, UUID.randomUUID().toString()));
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(Failure.class,
                () -> published.send(actor, app, id, "continue", "new-turn")).getMessage());
        assertEquals(1L, links.session(actor.principal(), id).path("configurationRevision").asLong());
    }
}
