package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;
import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoopGuardTest {
    @Test void alternatingReadsRequireARepeatedSequenceOfBothCallsAndResults() {
        var guard = new LoopGuard(new LoopGuard.Policy(3, 5));
        for (var actor : List.of("same", "changed")) {
            for (var key : List.of("A", "B", "A")) {
                assertFalse(guard.skip(actor, key, false));
                assertEquals(key, guard.observe(actor, key, key, false, JSON.createObjectNode()));
            }
            assertFalse(guard.skip(actor, "B", false));
            boolean same = actor.equals("same");
            assertEquals(same, guard.observe(actor, "B", same ? "B" : "new page", false, JSON.createObjectNode())
                    .contains(LoopGuard.REPLAN));
            assertEquals(same, guard.skip(actor, "A", false));
        }
    }

    @Test void freshReadRestartsRepetitionWindowButNotWriteLedger() {
        var guard = new LoopGuard();
        assertFalse(guard.skip("worker", "save", true));
        for (var result : List.of("first", "second")) {
            assertFalse(guard.skip("worker", "A", false));
            assertEquals("same", guard.observe("worker", "A", "same", false, JSON.createObjectNode()));
            assertFalse(guard.skip("worker", "A", false));
            assertTrue(guard.observe("worker", "A", "same", false, JSON.createObjectNode())
                    .contains(LoopGuard.REPLAN));
            assertTrue(guard.skip("worker", "A", false));
            assertFalse(guard.skip("worker", "B", false));
            assertEquals(result, guard.observe("worker", "B", result, false, JSON.createObjectNode()));
        }
        assertTrue(guard.skip("worker", "save", true));
    }

    @Test void changingRequestIdsCannotTurnFailuresIntoProgress() {
        var guard = new LoopGuard(new LoopGuard.Policy(3, 5));
        for (int i = 0; i < 5; i++) {
            String output = JSON.createObjectNode().put("requestId", i).put("success", false).toString();
            assertFalse(guard.skip(null, "page" + i, false));
            assertEquals(i >= 2, guard.observe(null, "page" + i, output, false, JSON.createObjectNode())
                    .contains(LoopGuard.REPLAN));
        }
        assertThrows(LoopGuard.Halt.class, () -> guard.plan(null, JSON.createArrayNode().add("retry")));
        assertThrows(LoopGuard.Halt.class, () -> guard.skip(null, "member", false));
    }

    @Test void configuredFalseReceiptOverridesGenericFailureFlag() {
        String policy = """
                {"receipts":[{"tool":"check","pointer":"/success","equals":false}]}
                """;
        var spec = new RuntimeAgentSpec("a", "tenant", "workspace", "key", "Agent", "model", "", 8, "",
                List.of(), List.of(new RuntimeAgentSpec.McpServerSpec("srv", "", List.of("check"), Map.of(), "")),
                Map.of(TaskAcceptance.FILE, policy), null);
        var checks = TaskAcceptance.read(spec, null);
        var guard = new LoopGuard(new LoopGuard.Policy(1, 3));
        String missing = "{\"requestId\":1,\"success\":true}";
        String found = "{\"requestId\":2,\"success\":false}";
        assertTrue(guard.observe(null, "lookup", missing, checks.result("check", missing), JSON.createObjectNode())
                .contains(LoopGuard.REPLAN));
        assertEquals(found, guard.observe(null, "lookup", found, checks.result("check", found), JSON.createObjectNode()));
        checks.check(JSON.createObjectNode());
        assertFalse(guard.stalled(null));
    }

    @Test void repeatedPlanIsStoppedAndRewordingCannotResetStagnation() {
        var guard = new LoopGuard(new LoopGuard.Policy(2, 3));
        var a = JSON.createArrayNode().add("check");
        var b = JSON.createArrayNode().add("recheck");
        assertFalse(guard.plan(null, a));
        assertTrue(guard.plan(null, a));
        assertThrows(LoopGuard.Halt.class, () -> guard.plan(null, a));
        assertFalse(guard.plan("worker", a));
        assertFalse(guard.plan("worker", b));
        assertTrue(guard.plan("worker", a));
        assertTrue(guard.plan("worker", b));
        assertThrows(LoopGuard.Halt.class, () -> guard.plan("worker", a));
    }

    @Test void approvalTimeoutBeforeDispatchHasNoUnknownSideEffect() {
        var checks = new TaskAcceptance();
        var terminal = JSON.createObjectNode().put("code", "RUNTIME_APPROVAL_TIMEOUT");
        checks.failed(terminal, "failed");
        assertFalse(terminal.has("business_status"));
        assertFalse(checks.writePending());
        assertThrows(IllegalStateException.class, checks::writeReturned);
        checks.dispatchingWrite();
        assertTrue(checks.writePending());
        checks.writeReturned();
        assertFalse(checks.writePending());
    }

    @Test void orderAndCallIdsCannotBypassButPaginationAndChangedResultsRemainAllowed() throws Exception {
        var guard = new LoopGuard();
        String op = LoopGuard.signature("lookup", JSON.readTree("{\"a\":1,\"b\":2}"));
        assertEquals(op, LoopGuard.signature("lookup", JSON.readTree("{\"b\":2,\"a\":1}")));
        var event = JSON.createObjectNode();
        for (int i=0; i<12; i++) {
            assertFalse(guard.skip("worker", op, false));
            assertEquals("page"+i, guard.observe("worker", op, "page"+i, false, event));
        }
        assertTrue(guard.observe("worker", op, "page11", false, event).contains(LoopGuard.REPLAN));
        assertTrue(guard.skip("worker", op, false));
        assertFalse(guard.skip("other", op, false));
        assertThrows(LoopGuard.Halt.class, () -> guard.skip("worker", op, false));
        assertFalse(guard.skip("worker", "new-page", false));
        guard.observe("worker", "new-page", "page12", false, event);
        assertFalse(guard.skip("worker", op, false));
        assertFalse(guard.skip("worker", "write", true));
        assertTrue(guard.skip("worker", "write", true));
    }

    @Test void consecutiveEmptyResultsOnDifferentToolsRequireIntervention() {
        var guard = new LoopGuard();
        for (int i=0; i<5; i++) {
            assertFalse(guard.skip(null, "op"+i, false));
            String observation = guard.observe(null, "op"+i, "null", false, JSON.createObjectNode());
            assertEquals(i>=2, observation.contains(LoopGuard.REPLAN));
        }
        assertThrows(LoopGuard.Halt.class, () -> guard.skip(null, "another", false));
    }

    @Test void unknownSideEffectsTakePriorityOverMissingOrPartialProof() throws Exception {
        var spec = new RuntimeAgentSpec("a", "tenant", "workspace", "key", "Agent", "model", "", 8, "",
                List.of(), List.of(), Map.of(TaskAcceptance.FILE, "{\"files\":[\"a.csv\",\"b.csv\"]}"), null);
        var checks = TaskAcceptance.read(spec, null);
        for (String code : List.of("RUNTIME_TOOL_UNKNOWN", "RUNTIME_TOOL_TIMEOUT", "RUNTIME_RUN_INTERRUPTED")) {
            var terminal = JSON.createObjectNode().put("code", code);
            checks.failed(terminal, "failed");
            assertEquals("unknown", terminal.path("business_status").asText(), code);
            checks.artifacts(JSON.readTree("[{\"name\":\"a.csv\",\"size\":412}]"));
            checks.failed(terminal, "failed");
            assertEquals("unknown", terminal.path("business_status").asText(), code);
            assertEquals(1, terminal.path("checks_passed").asInt());
        }
        var cancelled = JSON.createObjectNode();
        checks.dispatchingWrite();
        checks.failed(cancelled, "cancelled");
        assertEquals("unknown", cancelled.path("business_status").asText());
        checks.writeReturned();
        checks.failed(cancelled, "cancelled");
        assertEquals("cancelled", cancelled.path("business_status").asText());
    }

    @Test void proofComesFromActualArtifactAndMatchingStructuredToolOutput() throws Exception {
        var policy = """
                {"files":["report.csv"],"receipts":[{"tool":"save","pointer":"/data/success","equals":true}]}
                """;
        var runtime = new RuntimeAgentSpec("a","tenant","workspace","key","Agent","model","",8,"",
                List.of(), List.of(new RuntimeAgentSpec.McpServerSpec("srv","",List.of("save"),Map.of(),"")),
                Map.of(TaskAcceptance.FILE, policy), null);
        var checks = TaskAcceptance.read(runtime,null);
        var terminal = JSON.createObjectNode();
        checks.result("save", "success");
        checks.result("save", "{\"data\":{\"success\":false}}");
        checks.result("other", "{\"data\":{\"success\":true}}");
        checks.artifacts(JSON.readTree("[{\"name\":\"report.csv\",\"size\":0}]"));
        assertThrows(LoopGuard.Halt.class, () -> checks.check(terminal));
        assertEquals(0, terminal.path("checks_passed").asInt());
        checks.artifacts(JSON.readTree("[{\"name\":\"report.csv\",\"size\":412}]"));
        checks.failed(terminal, "failed");
        assertEquals("partial", terminal.path("business_status").asText());
        checks.result("save", "{\"data\":{\"success\":true}}");
        checks.check(terminal);
        assertEquals("completed", terminal.path("business_status").asText());
        assertTrue(checks.reminder().isEmpty());
    }
}
