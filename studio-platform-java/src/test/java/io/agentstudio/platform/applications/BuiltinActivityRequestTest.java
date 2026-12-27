package io.agentstudio.platform.applications;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

class BuiltinActivityRequestTest {
    private static Accounts.Actor actor(boolean admin) {
        return new Accounts.Actor("user", "space", "tenant", "admin", "admin", admin,
                "", "", "", "");
    }

    @Test
    void denyBeforeReadingOrTrustingScopeFromQuery() {
        String id = UUID.randomUUID().toString();
        String query = "action=start&createdAt=2026-12-26T01%3A02%3A03Z";
        var denied = assertThrows(Failure.class, () -> BuiltinActivityRequest.read(actor(false), null, id, query));
        assertEquals(403, denied.status);
        for (String bad : List.of(query + "&userId=another", query + "&action=message",
                query.replace("start", "queue_start"), "action=edit&createdAt=unknown", "action=save")) {
            var invalid = assertThrows(Failure.class, () -> BuiltinActivityRequest.read(actor(true), null, id, bad));
            assertEquals(400, invalid.status);
        }
    }
}
