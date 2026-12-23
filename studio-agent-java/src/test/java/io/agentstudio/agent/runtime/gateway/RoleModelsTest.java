package io.agentstudio.agent.runtime.gateway;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RoleModelsTest {
    @Test void acceptsOnlyOneAllowedChoiceOrAnExplicitClarification() {
        var allowed = Set.of("member", "RETHINK");
        assertEquals("member", RoleModels.choice("member", allowed));
        assertEquals("RETHINK", RoleModels.choice("{\"choice\":\"RETHINK\"}", allowed));
        assertEquals(":clarify", RoleModels.choice("{\"choice\":\":clarify\",\"question\":\"哪个订单？\"}", allowed));
        for (var text : List.of("tool", "{\"choice\":\"member\",\"arguments\":{}}",
                "{\"choice\":\"member\",\"choice\":\"RETHINK\"}", "{\"choice\":\"member\"} {}",
                "{\"choice\":\"unknown\"}", "{\"choice\":1}"))
            assertThrows(IllegalArgumentException.class, () -> RoleModels.choice(text, allowed));
    }

    @Test void planningCannotAddToolsOrExceedBudget() {
        assertEquals(List.of("a"), RoleModels.tasks("{\"tasks\":[\"a\"]}", 1));
        for (var text : List.of("{\"tasks\":[]}", "{\"tasks\":[\"a\",\"b\"]}",
                "{\"tasks\":[\"a\"],\"tool\":\"other\"}", "{\"tasks\":[\" \"]}"))
            assertThrows(IllegalArgumentException.class, () -> RoleModels.tasks(text, 1));
    }
}
