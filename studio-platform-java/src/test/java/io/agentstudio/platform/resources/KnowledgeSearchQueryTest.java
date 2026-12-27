package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

class KnowledgeSearchQueryTest {
    @Test void eightLibrariesShareOneFreshScopeQueryAndOneHydrationBatch() throws Exception {
        var fixture = new SkillPackagesApiTest();
        fixture.setup();
        var service = KnowledgePeer.create(fixture.resources, fixture.api.blobs, null);
        var actor = fixture.actor;
        var owner = actor.principal();
        var pins = JSON.createArrayNode();
        try (var timing = JdbcTiming.begin()) {
            service.require(owner, pins);
            assertTrue(service.search(owner, pins, "AX-700").isEmpty());
            assertEquals(0, timing.borrows());
            assertEquals(0, timing.statements());
        }
        String firstDocument = null;
        for (int i = 0; i < 8; i++) {
            var created = service.create(actor, id(), JSON.createObjectNode().put("name", "测试库" + i));
            String base = created.get("id").asText();
            pins.addObject().put("id", base).put("revision", "1");
            if (i > 1) continue; // Empty libraries must be retained, not treated as missing.
            var file = JSON.createObjectNode().put("name", "手册.md").put("folder", "售后")
                    .put("contentBase64", Base64.getEncoder().encodeToString(
                            ("AX-700 受控保修说明 " + i).getBytes(StandardCharsets.UTF_8)));
            String document = service.upload(actor, base, id(), file).get("id").asText();
            if (i == 0) firstDocument = document;
        }
        try (var timing = JdbcTiming.begin()) {
            service.require(owner, pins);
            assertEquals(1, timing.borrows());
            assertEquals(1, timing.statements());
        }
        try (var timing = JdbcTiming.begin()) {
            assertTrue(service.visible(owner, pins.get(0), firstDocument, "1"));
            assertEquals(1, timing.borrows());
            assertEquals(1, timing.statements());
        }
        for (int i = 0; i < 2; i++) {
            try (var timing = JdbcTiming.begin()) {
                assertEquals(2, service.search(owner, pins, "AX-700").size());
                assertEquals(1, timing.borrows());
                assertEquals(2, timing.statements());
            }
        }
        var stale = pins.deepCopy();
        ((ObjectNode) stale.get(7)).put("revision", "2");
        assertEquals("KNOWLEDGE_VERSION_CONFLICT", assertThrows(Failure.class,
                () -> service.require(owner, stale)).getMessage());
        assertEquals("KNOWLEDGE_VERSION_CONFLICT", assertThrows(Failure.class,
                () -> service.search(owner, stale, "AX-700")).getMessage());
        service.delete(actor, pins.get(0).get("id").asText(), firstDocument, id());
        assertEquals(1, service.search(owner, pins, "AX-700").size());
        fixture.db.tx(c -> update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE"
                + " WHERE space_id=? AND user_id=?", actor.spaceId(), actor.userId()));
        assertEquals("WORKSPACE_FORBIDDEN", assertThrows(Failure.class,
                () -> service.require(owner, pins)).getMessage());
        assertEquals("WORKSPACE_FORBIDDEN", assertThrows(Failure.class,
                () -> service.search(owner, pins, "AX-700")).getMessage());
    }
}
