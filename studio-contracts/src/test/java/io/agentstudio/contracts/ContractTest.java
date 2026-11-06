package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContractTest {
    @Test void javaAcceptsTheSameMcpFixturesAsTheWebClient() throws Exception {
        var mapper = new ObjectMapper();
        var fixtures = mapper.readTree(getClass().getResourceAsStream("/fixtures/mcp-binding.v1.json"));
        var validator = new ContractValidator("mcp-binding.v1.schema.json");
        for (var sample : fixtures.get("cases")) {
            ObjectNode value = fixtures.get("base").deepCopy();
            value.setAll((ObjectNode) sample.get("patch"));
            assertEquals(sample.get("valid").asBoolean(), validator.valid(value), sample.get("name").asText());
        }
        assertEquals("9007199254740993", fixtures.get("base").get("revision").asText());
        assertEquals(0, fixtures.get("base").at("/catalog/0/inputSchema/properties/offset/default").asInt());
        assertEquals("只读订单查询／中文", fixtures.get("base").at("/catalog/0/description").asText());
    }
    @Test void javaMatchesSharedResourceCases()throws Exception {
        var cases=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/legacy-resource-inputs.json"));
        for(var sample:cases)assertEquals(sample.path("valid").asBoolean(),new ContractValidator("legacy-"+sample.path("schema").asText()+".schema.json").valid(sample.path("input")),sample.path("name").asText());
    }
    @Test void agentAndFixedTeamTimeoutsAllowUpToTenMinutes() throws Exception {
        var mapper = new ObjectMapper();
        for (String schema : new String[]{"agent-definition", "fixed-team"}) {
            String fixture = schema.equals("agent-definition") ? "agent-model-parameters" : "fixed-team";
            var base = mapper.readTree(getClass().getResourceAsStream("/fixtures/" + fixture + ".json")).path("base");
            var validator = new ContractValidator(schema + ".v1.schema.json");
            for (long timeout : new long[]{999, 1000, 300001, 600000, 600001, Long.MAX_VALUE}) {
                ObjectNode value = base.deepCopy();
                ObjectNode limits = schema.equals("agent-definition") ? (ObjectNode) value.path("limits") : value;
                limits.put("timeoutMs", timeout);
                assertEquals(timeout >= 1000 && timeout <= 600000, validator.valid(value), schema + ": " + timeout);
            }
        }
    }
}
