package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExperienceDirectoryContractTest {
    @Test
    void validatesHomeAndExperiencePagination() throws Exception {
        var document = new ContractValidator("legacy-mobile-home.schema.json");
        try (var input = getClass().getResourceAsStream("/fixtures/experience-directory-v1.json")) {
            var cases = new ObjectMapper().readTree(input);
            for (String name : List.of("homeQuery", "experienceQuery", "homePage",
                    "previewQuery", "previewPage", "previewRun")) {
                var check = new ContractValidator("experience-directory.v1.schema.json", name);
                var group = cases.path(name);
                assertFalse(group.path("valid").isEmpty(), name);
                assertFalse(group.path("invalid").isEmpty(), name);
                for (var sample : group.path("valid")) {
                    assertTrue(check.valid(sample), name);
                    if (!name.equals("homePage")) continue;
                    for (var item : sample.path("items")) {
                        assertTrue(document.valid(item.path("document")));
                        ((ObjectNode) item).put("builtinTemplateKey", "doubao");
                        assertFalse(check.valid(sample), "built-in template");
                    }
                }
                for (var sample : group.path("invalid")) assertFalse(check.valid(sample), name);
            }
        }
    }
}
