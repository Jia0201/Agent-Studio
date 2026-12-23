package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.sql.Connection;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/** Platform projections and real media validation with an in-memory object store. */
class AssetLibraryTest {
    private final Accounts.Actor owner = actor("owner", "one");
    private final Accounts.Actor other = actor("other", "one");
    private final Accounts.Actor secondSpace = actor("owner", "two");
    private final Map<String, byte[]> objects = new HashMap<>();
    private int reads;
    private Callable<JsonNode> duringRead;
    private final ModelAssets.Blobs blobs = new ModelAssets.Blobs() {
        public void put(String key, byte[] value, String mime) {
            objects.put(key, value.clone());
        }

        public byte[] get(String key) throws Exception {
            reads++;
            if (duringRead != null) duringRead.call();
            return objects.get(key).clone();
        }
    };
    private Jdbc db;
    private Connection keep;
    private ModelAssets assets;
    private AssetLibrary library;
    private String session;

    private static Accounts.Actor actor(String user, String space) {
        return new Accounts.Actor(user, space, "tenant", "admin", "admin", true, "", "", "", "");
    }

    @BeforeEach
    void setup() throws Exception {
        var pool = new JdbcDataSource();
        pool.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        db = new Jdbc(pool);
        keep = db.connection();
        ProjectionFixture.install(keep);
        update(keep, "INSERT INTO studio_org_tenant_view (id,name,created_at) VALUES ('tenant','T',1)");
        for (String space : List.of("one", "two")) {
            update(keep, "INSERT INTO studio_org_space_view (id,tenant_id,name,is_default,created_at)"
                    + " VALUES (?,'tenant',?,?,1)", space, space, space.equals("one"));
        }
        for (String user : List.of("owner", "other")) {
            db.schema.createAccount(keep, user, user, "unused", user, true, 1);
            update(keep, "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role)"
                    + " VALUES ('tenant',?,'admin')", user);
        }
        for (var actor : List.of(owner, other, secondSpace)) {
            update(keep, "INSERT INTO studio_org_space_member_view (space_id,user_id,role)"
                    + " VALUES (?,?,'admin')", actor.spaceId(), actor.userId());
        }
        assets = new ModelAssets(new Resources(db, new byte[32], Set.of()), blobs, 1 << 20, 1 << 22);
        library = new AssetLibrary(assets);
        session = session("conversation");
    }

    @AfterEach
    void close() throws Exception {
        if (keep != null) keep.close();
    }

    private String session(String kind) throws Exception {
        String sessionId = id();
        update(keep, "INSERT INTO studio_model_asset_session_view"
                + " (id,tenant_id,space_id,user_id,kind,created_at) VALUES (?,?,?,?,?,1)",
                sessionId, owner.tenantId(), owner.spaceId(), owner.userId(), kind);
        return sessionId;
    }

    private JsonNode upload() throws Exception {
        return assets.put(owner, session, null, "图.png", "image/png", ModelAssetsTest.png());
    }

    private static ObjectNode pin(JsonNode asset) {
        return ((ObjectNode) asset).deepCopy().retain("id", "sessionId", "revision", "versionId", "sha256");
    }

    private JsonNode revise(JsonNode asset, Consumer<ObjectNode> edit) throws Exception {
        return db.tx(c -> {
            String id = asset.get("id").asText();
            var body = (ObjectNode) assets.record(c, owner, id, null, false);
            Resources.strip(body);
            edit.accept(body);
            return assets.resources.save(c, owner, ModelAssets.KIND, id, body, asset.get("revision").asLong());
        });
    }

    private static void denied(int status, Executable action) {
        assertEquals(status, assertThrows(Failure.class, action).status);
    }

    @Test
    void pagesReadyUploadsAndOutputsAcrossSessionsWithTiedCreationTimes() throws Exception {
        var image = upload();
        var audio = assets.put(owner, session("experiment"), null, "voice.wav", "audio/wav",
                ModelSpeechProviderTest.wav());
        var generated = revise(audio, b -> b.put("source", "generated").put("baseUrl", "private"));
        var thumb = assets.thumbnail(owner, image.get("id").asText());
        var video = revise(upload(), b -> b.put("mime", "video/mp4").put("category", "videos"));
        var failed = revise(upload(), b -> b.put("status", "upload_failed"));
        update(keep, "UPDATE studio_res_item_view SET created_at=1000 WHERE kind=?", ModelAssets.KIND);
        reads = 0;
        var all = library.list(owner, 100, null);
        assertEquals(2, all.path("items").size());
        assertTrue(all.path("nextCursor").isNull());
        var ids = new TreeSet<String>();
        for (var item : all.get("items")) {
            assertFalse(item.has("objectKey") || item.has("baseUrl") || item.has("createdByUserId"));
            assertTrue(ids.add(item.get("id").textValue()));
            assertEquals(item, library.requireReady(owner, pin(item)));
            if (item.has("source")) assertEquals("generated", item.get("source").asText());
        }
        assertEquals(Set.of(image.get("id").asText(), generated.get("id").asText()), ids);
        var first = library.list(owner, 1, null);
        assertEquals(ids.last(), first.at("/items/0/id").asText());
        String cursor = first.get("nextCursor").textValue();
        library.delete(owner, pin(first.at("/items/0")));
        var last = library.list(owner, 1, cursor);
        assertEquals(ids.first(), last.at("/items/0/id").asText());
        assertTrue(last.path("nextCursor").isNull());
        for (var hidden : List.of(thumb, video)) {
            denied(404, () -> library.read(owner, pin(hidden), 4096));
            denied(404, () -> library.delete(owner, pin(hidden)));
        }
        denied(409, () -> library.requireReady(owner, pin(failed)));
        denied(400, () -> library.list(owner, 0, null));
        denied(400, () -> library.list(owner, 101, null));
        denied(400, () -> library.list(owner, 1, ""));
        denied(400, () -> library.list(owner, 1, id()));
        assertEquals(0, reads);
    }

    @Test
    void administratorAndSameOwnerInAnotherSpaceCannotAccessAssetOrReuseCursor() throws Exception {
        var pin = pin(upload());
        reads = 0;
        for (var actor : List.of(other, secondSpace)) {
            assertTrue(library.list(actor, 10, null).path("items").isEmpty());
            denied(400, () -> library.list(actor, 1, pin.get("id").asText()));
            denied(404, () -> library.read(actor, pin, 4096));
            denied(404, () -> library.delete(actor, pin));
        }
        update(keep, "UPDATE studio_model_asset_session_view SET user_id=? WHERE id=?", other.userId(), session);
        assertTrue(library.list(owner, 10, null).path("items").isEmpty());
        denied(404, () -> library.read(owner, pin, 4096));
        denied(404, () -> library.delete(owner, pin));
        update(keep, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=? AND space_id=?",
                owner.userId(), owner.spaceId());
        denied(403, () -> library.list(owner, 10, null));
        denied(403, () -> library.requireReady(owner, pin));
        assertEquals(0, reads);
    }

    @Test
    void rejectsStaleAndMalformedPinsAndLimitBeforeBlobIo() throws Exception {
        var asset = upload();
        var pin = pin(asset);
        reads = 0;
        for (var bad : List.of(pin.deepCopy().put("revision", "2"), pin.deepCopy().put("extra", true),
                pin.deepCopy().put("sha256", "invalid"), pin.deepCopy().put("revision", 9007199254740992L))) {
            denied(400, () -> library.requireReady(owner, bad));
            denied(400, () -> library.delete(owner, bad));
        }
        for (var bad : List.of(pin.deepCopy().put("revision", 1),
                pin.deepCopy().put("versionId", id()), pin.deepCopy().put("sessionId", session("experiment")),
                pin.deepCopy().put("sha256", "0".repeat(64)))) {
            denied(409, () -> library.read(owner, bad, 4096));
            denied(409, () -> library.delete(owner, bad));
        }
        denied(413, () -> library.read(owner, pin, asset.get("size").asLong() - 1));
        var next = revise(asset, b -> b.put("name", "new.png"));
        denied(409, () -> library.delete(owner, pin));
        denied(409, () -> library.read(owner, pin, 4096));
        assertEquals(0, reads);
        assertArrayEquals(ModelAssetsTest.png(), library.read(owner, pin(next), asset.get("size").asLong()));
        objects.values().iterator().next()[0] ^= 1;
        denied(409, () -> library.read(owner, pin(next), 4096));
    }

    @Test
    void deletionReplaysOnlyItsExactPredecessorAndPreservesHistoryAndQuota() throws Exception {
        var original = upload();
        var current = revise(original, b -> b.put("reservedBytes", 1024));
        var pin = pin(current);
        var receipt = library.delete(owner, pin);
        assertEquals("deleted", receipt.path("status").asText());
        assertEquals(receipt, library.delete(owner, pin));
        denied(409, () -> library.delete(owner, pin(original)));
        denied(409, () -> library.delete(owner, pin.deepCopy().put("versionId", id())));
        var head = assets.record(keep, owner, pin.get("id").asText(), null, true);
        assertEquals(pin.get("revision").asLong() + 1, head.get("revision").asLong());
        denied(404, () -> library.read(owner, pin, 4096));
        assertTrue(library.list(owner, 10, null).get("items").isEmpty());
        assertArrayEquals(ModelAssetsTest.png(), assets.openPin(owner, pin).bytes());
        var small = new ModelAssets(assets.resources, blobs, 4096, 1024);
        denied(413, () -> small.put(owner, session, null, "new.png", "image/png", ModelAssetsTest.png()));
    }

    @Test
    void deletionWhileStorageIsReadingPreventsNewUse() throws Exception {
        var pin = pin(upload());
        duringRead = () -> library.delete(owner, pin);
        denied(404, () -> library.read(owner, pin, 4096));
        assertEquals(1, objects.size());
    }
}
