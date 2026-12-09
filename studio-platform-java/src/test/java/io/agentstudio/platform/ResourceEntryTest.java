package io.agentstudio.platform;

import org.junit.jupiter.api.Test;
import java.util.Set;
import static io.agentstudio.platform.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

class ResourceEntryTest {
    @Test void snapshotMatchesPagesAndRejectsRevokedAndForeignSessions() throws Exception {
        var fixture = new SkillWorkspaceApiTest();
        fixture.setup();
        var store = fixture.fixture;
        var accounts = new Accounts(store.db, true);
        var api = new AccountApi(accounts, store.resources, Set.of(), false);
        api.skillWorkspaces = fixture.api;
        api.mcpWorkspaces = new McpWorkspaceApi(new McpWorkspace(store.resources, (McpWorkspace.Gateway)null));
        api.mobileExperience = new MobileExperienceApi(store.resources, null);
        var home = api.mobileExperience.homes;
        home.initialize(store.actor);
        for (int i=0; i<13; i++)
            fixture.save(fixture.doc("instruction").put("name","page-"+i),"page-"+i);
        var scope = session(store,store.actor.userId(),store.actor.spaceId(),"b".repeat(64));
        var entry = node(ResourceEntry.read(api, scope));
        assertEquals(store.actor.userId(),entry.at("/actor/userId").asText());
        assertEquals(fixture.api.list(store.actor,1,12,"","all"),entry.get("skills"));
        assertEquals(13,entry.at("/skills/total").asInt());
        assertEquals(12,entry.at("/skills/items").size());
        assertEquals(node(home.list(store.actor)),entry.get("homes"));
        var other = accounts.bootstrap("19900000809","Controlled-package-test","Other workspace");
        var foreign = session(store,other.get("userId"),other.get("workspaceId"),"c".repeat(64));
        var empty = node(ResourceEntry.read(api,foreign));
        assertEquals(0,empty.at("/homes/items").size());
        assertEquals(0,empty.at("/skills/total").asInt());
        store.db.read(c->update(c,"UPDATE studio_v2_login_session SET revoked=TRUE WHERE token_hash=?",scope.sessionHash()));
        assertEquals(401,assertThrows(ConfigurationStore.Failure.class,()->ResourceEntry.read(api,scope)).status);
    }

    private WorkspaceDirectory.Scope session(SkillPackagesApiTest store,String user,String space,String token) throws Exception {
        long now = System.currentTimeMillis();
        var scope = WorkspaceDirectory.Scope.session(token);
        store.db.read(c->update(c,"INSERT INTO studio_v2_login_session VALUES (?,?,?,?,?,FALSE)",
                scope.sessionHash(),user,space,now+600000,now));
        return scope;
    }
}
