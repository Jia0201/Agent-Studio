package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ExperienceConsumerContractTest {
 @Test void consumerIdentityInputsMatchSharedJavascriptExamples()throws Exception{var fixture=new ObjectMapper().readTree(getClass().getResourceAsStream("/fixtures/experience-consumers.json"));for(var sample:fixture.path("cases"))assertEquals(sample.path("valid").asBoolean(),new ContractValidator("experience-consumer-"+sample.path("schema").asText()+".schema.json").valid(sample.path("input")),sample.path("name").asText());}
}
