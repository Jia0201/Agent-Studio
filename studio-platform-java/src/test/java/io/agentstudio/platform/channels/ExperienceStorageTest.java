package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

class ExperienceStorageTest {
    private final ExperienceChannelApiTest app = new ExperienceChannelApiTest();

    @BeforeEach
    void start(@TempDir Path pins) throws Exception {
        app.pins = pins;
        app.setup();
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    private ExperienceConsumers.Consumer authorized(String access) throws Exception {
        return app.consumers.authenticate("Bearer " + access, ExperienceChannelApiTest.H5);
    }

    private long bindings() throws Exception {
        return app.db.read(c -> number(one(c, """
                SELECT COUNT(*) AS total FROM studio_experience_binding
                 WHERE tenant_id=? AND space_id=? AND experience_id=?
                """, app.owner.tenantId(), app.owner.spaceId(), app.experienceId), "total"));
    }

    @Test
    void firstAndNextUseOneBindingWithoutRehydratingTheSameConfiguration() throws Exception {
        String access = app.token(app.preview());
        String session;
        int before = app.gateway.catalogReads.get();
        var input = node(Map.of("input", "hello"));
        try (var timing = JdbcTiming.begin()) {
            session = app.channel.send(authorized(access), input, "first").get("sessionId").asText();
            assertTrue(timing.fields().contains("turnPhasesMsSql=AUTH:"));
            assertTrue(timing.fields().contains(",CREATE:"));
            assertTrue(timing.fields().contains(",ACK:"));
            assertTrue(timing.statements() <= 7, "first=" + timing.statements());
        }
        assertEquals(1, bindings());
        assertEquals(before, app.gateway.catalogReads.get());
        assertEquals(1, app.gateway.creationKeys.size());
        assertTrue(session.matches("exec_[0-9a-f]{32}"));
        assertTrue(app.gateway.identities.containsKey(session));
        assertEquals(1, app.db.read(c -> number(one(c, """
                SELECT COUNT(*) AS total FROM studio_experience_binding b
                JOIN studio_agent_session s ON s.session_id=b.session_id AND s.user_id=b.consumer_id
                JOIN studio_agent_delivery d ON d.session_id=s.session_id AND d.user_id=s.user_id
                WHERE b.session_id=? AND s.official_runtime_session_id=? AND s.official_session_id=?
                """, session, session, session), "total")).longValue());
        int catalogReads = app.gateway.catalogReads.get();
        app.complete(access, session, "answer");
        try (var timing = JdbcTiming.begin()) {
            app.channel.send(authorized(access), node(Map.of("sessionId", session, "input", "again")), "next");
            assertTrue(timing.fields().contains(",RESUME:"));
            assertTrue(timing.statements() <= 6, "next=" + timing.statements());
        }
        assertEquals(session, app.channel.send(authorized(access), input, "first").get("sessionId").asText());
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> app.channel.send(authorized(access), node(Map.of("input", "changed")), "first")).status);
        assertEquals(1, bindings());
        assertEquals(catalogReads, app.gateway.catalogReads.get());
        assertEquals(2, app.gateway.turns.get());
        assertTrue(app.gateway.eventQueries.isEmpty());
        assertEquals(0, app.gateway.httpTurns.get());
    }

    @Test
    void coldPlatformUsesOnlyThePinnedGatewayReference() throws Exception {
        String access = app.token(app.preview());
        var cold = new ExecutionLinks(app.db.source, app.configurations, app.compiler, app.gateway.client());
        var channel = new ExperienceChannelApi(app.consumers, new GrantedExperienceExecution(app.configurations, cold));
        int catalogs = app.gateway.catalogReads.get();
        app.gateway.failRegistration = true;
        try (var timing = JdbcTiming.begin()) {
            channel.send(authorized(access), node(Map.of("input", "hello")), "cold");
            assertTrue(timing.statements() <= 7, "cold=" + timing.statements());
        }
        assertEquals(catalogs, app.gateway.catalogReads.get());
        assertEquals(1, app.gateway.refReads.get());
        assertEquals(1, app.gateway.turns.get());
    }

    @Test
    void uncertainChatCreationDoesNotExposeAnEmptyBindingOrCreateTwice() throws Exception {
        String access = app.token(app.preview());
        var input = node(Map.of("input", "hello"));
        app.gateway.failChat = true;
        assertThrows(ConfigurationStore.Failure.class, () -> app.channel.send(authorized(access), input, "once"));
        app.gateway.failChat = false;
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> app.channel.send(authorized(access), input, "once")).status);
        assertEquals(0, bindings());
        assertEquals(1, app.gateway.chats.get());
        assertEquals(0, app.gateway.turns.get());
    }

    @Test
    void losingMembershipBlocksCachedAccessAndFirstBinding() throws Exception {
        String access = app.token(app.preview());
        var consumer = authorized(access);
        var directory = new ExperienceSessionDirectory(consumer.runtimePrincipal(), app.experienceId, "preview");
        String id = java.util.UUID.randomUUID().toString();
        var first = new ExperienceSessionDirectory.First(directory, id, Passwords.digest("first"), false,
                consumer.snapshot().publication(), app.owner.principal(), consumer.previewSessionHash(),
                consumer.expiresAt(), io.agentstudio.platform.identity.Accounts.SESSION_IDLE_MS);
        app.db.tx(c -> {
            return update(c, """
                    UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND user_id=?
                    """, app.owner.spaceId(), app.owner.userId());
        });
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class, () -> authorized(access)).status);
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class, () -> app.db.tx(c -> {
            first.bind(c, "exec_" + "1".repeat(32));
            return null;
        })).status);
        assertEquals(0, bindings());
        assertEquals(0, app.gateway.turns.get());
    }

    @Test
    void outerRollbackDiscardsPreviewAccessAndAudit() throws Exception {
        var input = node(Map.of("audienceOrigin", ExperienceChannelApiTest.H5,
                "expectedRevision", app.experiences.owned(app.owner, app.experienceId).get("revision").asText()));
        assertThrows(IllegalStateException.class, () -> app.db.tx(c -> {
            app.consumers.previewAccess(app.owner, app.experienceId, input, "rollback");
            throw new IllegalStateException("rollback after audit");
        }));
        assertNull(app.db.read(c -> one(c, "SELECT id FROM studio_experience_preview_access WHERE experience_id=?", app.experienceId)));
        var access = app.consumers.previewAccess(app.owner, app.experienceId, input, "rollback");
        assertEquals("preview", authorized(app.token(access)).identityKind());
    }

    @Test
    void freshStoreRestoresPreviewAndOldBindingAlongsideIndexedHistory() throws Exception {
        String access = app.token(app.preview());
        var consumer = authorized(access);
        var principal = consumer.runtimePrincipal();
        var first = app.send(access, "hello", null, "one");
        String gateway = first.get("sessionId").asText();
        String session = java.util.UUID.randomUUID().toString();
        var directory = new ExperienceSessionDirectory(principal, app.experienceId, "preview");
        app.db.tx(c -> {
            var row = directory.find(c, gateway, false);
            update(c, "UPDATE studio_agent_session SET session_id=? WHERE session_id=?", session, gateway);
            update(c, "UPDATE studio_agent_delivery SET session_id=? WHERE session_id=?", session, gateway);
            String id = text(row, "binding_id");
            var old = ExperienceApplications.object().put("consumerId", consumer.id())
                    .put("identityKind", "preview").put("experienceId", app.experienceId)
                    .put("firstRequestHash", Passwords.digest(json(node(Map.of("input", "hello")))))
                    .put("sessionId", session);
            old.set("publication", consumer.snapshot().publication());
            update(c, "DELETE FROM studio_experience_binding WHERE binding_id=?", id);
            update(c, """
                    INSERT INTO studio_res_item_view
                      (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at)
                    VALUES (?,?,?,?,?,1,FALSE,?)
                    """, id, principal.tenantId(), principal.workspaceId(), consumer.id(),
                    ExperienceChannelApi.KIND, System.currentTimeMillis());
            app.resources.writeChannelVersion(c, principal, consumer.id(), ExperienceChannelApi.KIND,
                    id, 1, old, System.currentTimeMillis());
            return null;
        });
        var store = new ConfigurationStore(app.db.source);
        var experiences = new ExperienceApplications(app.resources, store, null, () -> true, () -> true);
        var consumers = new ExperienceConsumers(app.resources, app.accounts, experiences,
                java.util.Set.of(ExperienceChannelApiTest.H5));
        var restored = consumers.authenticate("Bearer " + access, ExperienceChannelApiTest.H5);
        assertEquals(consumer.snapshot().publication(), restored.snapshot().publication());
        var channel = new ExperienceChannelApi(consumers, new GrantedExperienceExecution(store, app.links));
        assertEquals(session, channel.send(restored, node(Map.of("input", "hello")), "one").get("sessionId").asText());
        assertEquals(0, bindings());
        app.send(access, "second", null, "two");
        assertEquals(1, bindings());
        assertEquals(2, app.get(access, "/sessions").get("items").size());
        assertEquals(2, app.gateway.turns.get());
        assertEquals(2, app.gateway.chats.get());
    }
}
