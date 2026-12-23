package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.channels.MobileExperienceApi;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;

class ResourceEntryTest {
    @Test
    void snapshotMatchesPagesAndRejectsRevokedAndForeignSessions() throws Exception {
        var fixture = new SkillWorkspaceApiTest();
        fixture.setup();
        var store = fixture.fixture;
        var accounts = new Accounts(store.db, true);
        var mobile = new MobileExperienceApi(store.resources, null);
        var mcp =
                new McpWorkspaceApi(new McpWorkspace(store.resources, (McpWorkspace.Gateway) null));
        var api = new ResourceEntry(accounts, fixture.api, mcp, mobile.homes::directoryRecord);
        var home = mobile.homes;
        home.initialize(store.actor);
        for (int i = 0; i < 13; i++)
            fixture.save(fixture.doc("instruction").put("name", "page-" + i), "page-" + i);
        var scope = session(store, store.actor.userId(), store.actor.spaceId(), "b".repeat(64));
        var entry = node(api.read(scope));
        assertEquals(store.actor.userId(), entry.at("/actor/userId").asText());
        assertEquals(fixture.api.list(store.actor, 1, 12, "", "all"), entry.get("skills"));
        assertEquals(13, entry.at("/skills/total").asInt());
        assertEquals(12, entry.at("/skills/items").size());
        assertEquals(12, entry.at("/skills/pageSize").asInt());
        assertEquals(12, entry.at("/mcp/pageSize").asInt());
        assertEquals(node(home.list(store.actor)), entry.get("homes"));
        var other = accounts.bootstrap("19900000809", "Controlled-package-test", "Other workspace");
        var foreign = session(store, other.get("userId"), other.get("workspaceId"), "c".repeat(64));
        var empty = node(api.read(foreign));
        assertEquals(0, empty.at("/homes/items").size());
        assertEquals(0, empty.at("/skills/total").asInt());
        store.db.read(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET revoked=TRUE WHERE"
                                        + " token_hash=?",
                                scope.sessionHash()));
        assertEquals(
                401, assertThrows(ConfigurationStore.Failure.class, () -> api.read(scope)).status);
    }

    private WorkspaceScope session(
            SkillPackagesApiTest store, String user, String space, String token) throws Exception {
        long now = System.currentTimeMillis();
        var scope = WorkspaceScope.session(token);
        store.db.read(
                c ->
                        update(
                                c,
                                "INSERT INTO studio_auth_session_view (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                                scope.sessionHash(),
                                user,
                                space,
                                now + 600000,
                                now));
        return scope;
    }
}
