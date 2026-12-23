package io.agentstudio.contracts;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class SkillWorkspaceContractTest {
 private static final ObjectMapper JSON=new ObjectMapper();
 @Test void binaryAndIncompleteDraftFixturesRemainDrafts()throws Exception{var doc=JSON.readTree(getClass().getResourceAsStream("/fixtures/skill-workspace-document.json"));var v=new ContractValidator("skill-workspace-document.schema.json");assertTrue(v.valid(doc));var script=(ObjectNode)doc.deepCopy();script.putArray("files");assertTrue(v.valid(script));script.put("skillType","script");assertFalse(v.valid(script));var invalid=(ObjectNode)doc.deepCopy();invalid.put("expectedRevision",1);assertFalse(v.valid(invalid));invalid.remove("expectedRevision");invalid.put("ownerId","other");assertFalse(v.valid(invalid));}
 @Test void unsafePathsAndFalseRuntimeClaimsAreRejected()throws Exception{var doc=(ObjectNode)JSON.readTree(getClass().getResourceAsStream("/fixtures/skill-workspace-document.json"));var v=new ContractValidator("skill-workspace-document.schema.json");for(String path:java.util.List.of("../escape","/absolute","a/../b","a\\b","a//b","a/")){var altered=doc.deepCopy();((ObjectNode)altered.path("files").get(0)).put("path",path);assertFalse(v.valid(altered),path);}var diagnostic=(ObjectNode)JSON.readTree(getClass().getResourceAsStream("/fixtures/skill-workspace-validation.json"));var checks=new ContractValidator("skill-workspace-validation.schema.json");assertTrue(checks.valid(diagnostic));diagnostic.put("runtimeVerified",true);assertFalse(checks.valid(diagnostic));}
}
