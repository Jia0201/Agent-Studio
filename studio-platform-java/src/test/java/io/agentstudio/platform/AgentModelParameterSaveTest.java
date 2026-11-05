package io.agentstudio.platform;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentModelParameterSaveTest {
    @Test void savingResolvesTheAdapterAndRejectsInvalidParametersBeforePersisting() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source);
        db.read(connection -> {
            for (String file : List.of("V001__configuration.sql", "V003__accounts_resources.sql")) {
                var script = new String(getClass().getResourceAsStream("/db/" + file).readAllBytes());
                for (String sql : script.split(";")) if (!sql.isBlank()) connection.createStatement().execute(sql);
            }
            return null;
        });
        var identity = new Accounts(db, true).bootstrap("19900000405", "Controlled-protocol-password", "Test");
        var actor = db.read(connection -> Accounts.actor(Jdbc.one(connection,
            Accounts.CONTEXT + " AND u.id=? AND s.id=?", identity.get("userId"), identity.get("workspaceId")), ""));
        var json = ConfigurationStore.JSON;
        var resources = new Resources(db, new byte[32], Set.of("http://127.0.0.1:18107/v1"));
        var store = new ConfigurationStore(source).freezeWith(new ExecutionResources(resources)::freezeDefinition);
        var fixture = json.readTree(getClass().getResourceAsStream("/fixtures/agent-model-parameters.json"));
        int request = 0;
        for (String adapter : List.of("openai", "openai-responses", "anthropic")) {
            var connection = json.valueToTree(resources.customConnection(actor, json.valueToTree(Map.of(
                "name", "Controlled", "protocol", adapter.equals("anthropic") ? "anthropic" : "openai",
                "baseUrl", "http://127.0.0.1:18107/v1", "credentialAlias", "Fixture", "apiKey", "controlled-key"))));
            var config = (ObjectNode) json.valueToTree(Map.of("name", "Controlled", "model", "controlled",
                "providerId", connection.path("providerId").asText(), "credentialId", connection.path("credentialId").asText(),
                "capabilities", Map.of("operations", List.of("chat"), "parameters", List.of("temperature"))));
            config.putObject("endpointConfig").putObject("chat").put("adapter", adapter);
            var deployment = resources.deployment(actor, null, config);
            for (var sample : fixture.path("adapterCases")) {
                if (!sample.path("adapter").asText().equals(adapter)) continue;
                var definition = (ObjectNode) fixture.path("base").deepCopy();
                var member = (ObjectNode) definition.path("members").get(0);
                member.putObject("model").put("id", deployment.path("id").asText())
                    .put("revision", deployment.path("revision").asText());
                member.set("parameters", sample.path("parameters"));
                String key = "parameter-case-" + request++;
                if (sample.path("valid").asBoolean()) {
                    var saved = store.save(actor.principal(), null, null, key, definition);
                    assertEquals(sample.path("parameters"), saved.at("/definition/members/0/parameters"));
                } else {
                    assertThrows(ConfigurationStore.Failure.class,
                        () -> store.save(actor.principal(), null, null, key, definition), sample.path("name").asText());
                }
            }
        }
    }
}
