package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FixedMemoryContractTest {
    @Test void javaAndTypeScriptUseIdenticalFixedMemoryCases()throws Exception{
        var cases=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/fixed-memory.json"));
        for(var sample:cases)assertEquals(sample.path("valid").asBoolean(),
            new ContractValidator(sample.path("schema").asText()+".schema.json").valid(sample.path("input")),sample.path("name").asText());
    }
}
