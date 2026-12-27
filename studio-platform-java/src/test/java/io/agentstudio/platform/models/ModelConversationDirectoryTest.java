package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModelConversationDirectoryTest {
    @Test
    void scopesAndFiltersBeforeCountingAndPagingBeyondLegacyLimit() throws Exception {
        var db = ModelDatabaseFixture.install();
        var actor = new Accounts.Actor("member","space","tenant","member","member",false,"","","","");
        db.tx(c -> {
            for (int i = 0; i < 207; i++) {
                update(c, "INSERT INTO studio_model_conversation_view"
                        + " (id,tenant_id,space_id,user_id,title,created_at) VALUES (?,?,?,?,?,?)",
                        "thread-" + (1000 + i), i == 204 ? "other" : "tenant", i == 205 ? "other" : "space",
                        i == 206 ? "other" : "member", i % 2 == 0 ? "Query_100%" : "queryX1000", i / 2 * 1000L);
            }
            assertEquals(200, ((List<?>) ModelConversationDirectory.list(c,actor,Map.of())).size());
            var last = ConfigurationStore.JSON.valueToTree(ModelConversationDirectory.list(c,actor,
                    Map.of("page","5","pageSize","48")));
            assertEquals(204, last.path("total").asInt());
            assertEquals(12, last.path("items").size());
            assertEquals("thread-1000", last.at("/items/11/id").asText());
            var filtered = ConfigurationStore.JSON.valueToTree(ModelConversationDirectory.list(c,actor,
                    Map.of("search","query_100%", "from","1970-01-01T00:00:01Z","to","1970-01-01T00:00:03Z")));
            assertEquals(3, filtered.path("total").asInt());
            assertEquals("thread-1006",filtered.at("/items/0/id").asText());
            assertThrows(ConfigurationStore.Failure.class,
                    () -> ModelConversationDirectory.list(c,actor,Map.of("page","0")));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> ModelConversationDirectory.list(c,actor,Map.of("pageSize","101")));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> ModelConversationDirectory.list(c,actor,Map.of("from","2026-02-30")));
            return null;
        });
    }
}
