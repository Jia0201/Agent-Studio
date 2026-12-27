package io.agentstudio.platform.applications;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.Test;

class PublishedRevisionReadTest {
    @Test
    void readsActiveReleaseAndReceiptOnceWithoutSelectingNewerDraft() throws Exception {
        var fixture = new AgentPublicationsTest();
        fixture.setup();
        var owner = fixture.actor.principal();
        var live = fixture.publish(1, 0, "publish");
        String deployment = live.at("/deployment/id").asText();
        var expected = fixture.store.get(owner, fixture.agent, 1L);
        fixture.store.save(owner, fixture.agent, 1L, "draft", AgentPublicationsTest.definition("Draft"));

        try (var timing = JdbcTiming.begin()) {
            var published = fixture.store.publishedRevision(owner, fixture.agent);
            assertEquals(1, timing.statements());
            assertEquals(expected, published.saved());
            AgentPublicationsTest.assertSameHttpJson(
                    AgentPublicationsTest.receipt(expected), published.registration());
        }
        for (boolean opening : new boolean[] {true, false}) {
            try (var timing = JdbcTiming.begin()) {
                var plaza = fixture.store.byPlazaDeployment(owner, deployment, opening);
                assertEquals(1, timing.statements());
                assertEquals(live.at("/release/id").asText(), plaza.releaseId());
                assertEquals(expected, plaza.revision().saved());
                assertEquals(opening, plaza.revision().registration() != null);
            }
        }
    }

    @Test
    void rejectsWrongWorkspaceAndMismatchedSnapshot() throws Exception {
        var fixture = new AgentPublicationsTest();
        fixture.setup();
        var live = fixture.publish(1, 0, "publish");
        var owner = fixture.actor.principal();
        var other = new WorkspacePrincipal(owner.tenantId(), "other", owner.userId());
        assertEquals("AGENT_NOT_PUBLISHED", assertThrows(ConfigurationStore.Failure.class,
                () -> fixture.store.publishedRevision(other, fixture.agent)).getMessage());
        fixture.db.tx(c -> Jdbc.update(c,
                "UPDATE studio_agent_release_view SET configuration_hash=? WHERE id=? AND tenant_id=? AND space_id=?",
                "0".repeat(64), live.at("/release/id").asText(), owner.tenantId(), owner.workspaceId()));
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> fixture.store.publishedRevision(owner, fixture.agent)).getMessage());
    }
}
