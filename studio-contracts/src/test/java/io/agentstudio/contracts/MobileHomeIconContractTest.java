package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class MobileHomeIconContractTest {
    @Test
    void validatesIconOnBothHomeAndPublishedExperience() throws Exception {
        var home = new ContractValidator("legacy-mobile-home.schema.json");
        var experience = new ContractValidator("experience-detail.schema.json");
        var mapper = new ObjectMapper();
        try (var icons = getClass().getResourceAsStream("/fixtures/mobile-home-icons.json");
                var responses = getClass().getResourceAsStream("/fixtures/experience-responses.json")) {
            var samples = mapper.readTree(icons);
            var published = mapper.readTree(responses).required("publishedDetail");
            for (var group : List.of("valid", "invalid")) {
                boolean expected = group.equals("valid");
                for (var sample : samples.required(group)) {
                    var detail = published.deepCopy();
                    var document = (ObjectNode) detail.requiredAt("/publication/presentation/document");
                    document.remove("iconAssetId");
                    document.setAll((ObjectNode) sample);
                    assertEquals(expected, home.valid(document), sample::toString);
                    assertEquals(expected, experience.valid(detail), sample::toString);
                }
            }
        }
    }
}
