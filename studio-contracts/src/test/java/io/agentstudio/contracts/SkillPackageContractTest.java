package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class SkillPackageContractTest {
 @Test void javaReadsSamePositiveAndNegativePackagesAndHashAsJavaScript()throws Exception{
  var mapper=new ObjectMapper();var fixture=mapper.readTree(getClass().getResourceAsStream("/fixtures/legacy-skill-package.json"));var validator=new ContractValidator("legacy-skill-package.schema.json");
  for(var sample:fixture.path("cases")){ObjectNode value=fixture.path("base").deepCopy();value.setAll((ObjectNode)sample.path("patch"));assertEquals(sample.path("valid").asBoolean(),validator.valid(value),sample.path("name").asText());}
  var files=new TreeMap<String,String>();for(var f:fixture.at("/base/files")){assertEquals(f.path("sha256").asText(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(f.path("contentBase64").asText()))));files.put(f.path("path").asText(),f.path("sha256").asText());}
  var manifest=mapper.createArrayNode();for(var entry:files.entrySet())manifest.addObject().put("path",entry.getKey()).put("sha256",entry.getValue());assertEquals(fixture.at("/base/packageHash").asText(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(manifest))));
 }
}
