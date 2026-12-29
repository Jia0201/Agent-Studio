package io.agentstudio.observability;

import static io.agentstudio.observability.security.ScopeSecurityFilter.hmacSha256Hex;
import static io.agentstudio.observability.security.ScopeSecurityFilter.sha256Hex;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentstudio.observability.persistence.IsolatedObservationDatabase;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "studio.obs.env=test", "studio.obs.verify-schema=true", "studio.obs.capture-content=false"
})
class WorkspaceTurnPreviewTest extends IsolatedObservationDatabase {
    private static final String PROXY = UUID.randomUUID().toString();
    private static final String TURN = UUID.randomUUID().toString();
    private static final String TOKEN = UUID.randomUUID().toString();
    private static final String SIGNATURE = "X-Studio-Turn-Signature";
    private final String session = UUID.randomUUID().toString();
    private final String run = UUID.randomUUID().toString();
    private final String hash = sha256Hex(String.join("\n", "studio:observed:v1", "local", "local", session, run));
    private final String trace = hash.substring(0, 32);
    private MockMvc mvc;

    @DynamicPropertySource
    static void secrets(DynamicPropertyRegistry properties) {
        properties.add("studio.obs.proxy-secret", () -> PROXY);
        properties.add("studio.obs.turn-secret", () -> TURN);
        properties.add("studio.obs.ingest-token-sha256", () -> sha256Hex(TOKEN));
        // Even an explicitly authorized reader must not see the workbench transcript.
        properties.add("studio.obs.ingest-token-permissions", () -> "ingest,read");
    }

    @BeforeEach
    void setup(@Autowired WebApplicationContext context, @Autowired ScopeSecurityFilter filter) {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    }

    private String envelope() {
        return """
                {"spans":[{"trace_id":"%s","span_id":"%s","name":"invoke_agent","kind":"agent",
                "operation_name":"invoke_agent","service_name":"studio-agent-java","agent_id":"agent-1",
                "session_id":"%s","run_id":"%s","start_time_ms":100,"end_time_ms":260,"status":"ok",
                "attributes":{"studio.run_status":"succeeded","studio.engine":"agentscope-service-java-2.0.5",
                "studio.configuration_revision":"1","studio.observation_source":"gateway_run_window",
                "studio.start_sequence":2,"studio.end_sequence":7,"studio.usage_captured":false},
                "turn_preview":{"query":"本轮 TurnQueryExample person@example.org","reply":"答复 TurnReplyExample"}}]}
                """.formatted(trace, hash.substring(32, 48), session, run);
    }

    private MockHttpServletRequestBuilder ingest(String body) {
        return post("/v1/spans").header("Authorization", "Bearer " + TOKEN)
                .contentType("application/json").content(body.getBytes(UTF_8));
    }

    private String signature(String body) {
        return hmacSha256Hex(TURN.getBytes(UTF_8), "studio-obs-turn-v1\nPOST\n/v1/spans\nlocal\nlocal\n" + sha256Hex(body));
    }

    private MockHttpServletRequestBuilder read(String workspace, String path, String query, boolean turns) {
        String ts = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String canonical = String.join("\n", "GET", path, query, "local", workspace, "member-b", ts, nonce);
        var request = get(path + (query.isEmpty() ? "" : "?" + query))
                .header("X-Studio-Tenant", "local").header("X-Studio-Workspace", workspace)
                .header("X-Studio-Subject", "member-b").header("X-Studio-Timestamp", ts)
                .header("X-Studio-Nonce", nonce)
                .header("X-Studio-Signature", hmacSha256Hex(PROXY.getBytes(UTF_8), "studio-obs-v1\n" + canonical));
        if (turns) request.header(SIGNATURE, hmacSha256Hex(TURN.getBytes(UTF_8), "studio-obs-turn-v1\n" + canonical));
        return request;
    }

    private String ok(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(UTF_8);
    }

    @Test
    void signedChildrenStayInsideTheirTurnAndOnlyRootCarriesText() throws Exception {
        String child = """
                {"trace_id":"%s","span_id":"1111111111111111","parent_span_id":"%s","kind":"agent",
                "name":"support","session_id":"%s","run_id":"%s","service_name":"studio-agent-java",
                "start_time_ms":120,"end_time_ms":200,"status":"ok"}
                """.formatted(trace, hash.substring(32, 48), session, run).trim();
        String model = child.replace("1111111111111111", "2222222222222222")
                .replace(hash.substring(32, 48), "1111111111111111").replace("\"agent\"", "\"llm\"");
        String tool = model.replace("2222222222222222", "3333333333333333").replace("\"llm\"", "\"tool\"");
        String batch = envelope().replace("]}", "," + child + "," + model + "," + tool + "]}");
        for (String invalid : new String[]{model.replace(run, UUID.randomUUID().toString()),
                model.replace("1111111111111111", "4444444444444444"), model.replace("120", "90"),
                model.replace("\"status\":\"ok\"", "\"status\":true"),
                model.replace("\"start_time_ms\":120", "\"start_time_ms\":\"120\""),
                model.replace("\"name\":", "\"output\":\"no\",\"name\":"), child}) {
            String body = batch.replace(model, invalid);
            mvc.perform(ingest(body).header(SIGNATURE, signature(body))).andExpect(status().is(422));
        }
        ok(ingest(batch).header(SIGNATURE, signature(batch)));
        ok(ingest(batch).header(SIGNATURE, signature(batch)));
        var json = new tools.jackson.databind.ObjectMapper();
        var detail = json.readTree(ok(read("local", "/v1/traces/" + trace, "", true)));
        assertEquals(4, detail.get("spans").size());
        assertEquals(1, detail.at("/trace/llm_call_count").asInt());
        assertEquals(1, detail.at("/trace/tool_call_count").asInt());
        assertEquals(1, detail.at("/trace/handoff_count").asInt());
        for (var span : detail.get("spans")) {
            if (span.hasNonNull("parent_span_id")) assertFalse(span.toString().contains("TurnQueryExample"));
        }
        var overview = json.readTree(ok(read("local", "/v1/metrics/overview", "", true)));
        assertFalse(overview.has("agents"));
        var agents = json.readTree(ok(read("local", "/v1/agents", "q=AGENT-1&limit=12&offset=0", true)));
        assertTrue(agents.get("items").toString().contains("agent-1"));
        assertFalse(agents.toString().contains("TurnQueryExample"));
        assertFalse(agents.toString().contains("TurnReplyExample"));
        assertFalse(ok(read("other", "/v1/agents", "", true)).contains("agent-1"));
        var calls = ok(read("local", "/v1/calls", "agent_id=agent-1&limit=12", true));
        assertTrue(calls.contains("TurnQueryExample"));
        assertFalse(calls.contains("person@example.org"));
        assertTrue(calls.contains(trace));
        for (var field : java.util.List.of("output_preview", "TurnReplyExample", "spans", "tool_names", "evaluations", "run_id"))
            assertFalse(calls.contains(field), field);
        assertFalse(ok(read("local", "/v1/calls", "agent_id=agent-1", false)).contains("TurnQueryExample"));
        assertFalse(ok(read("other", "/v1/calls", "agent_id=agent-1", true)).contains(trace));
        assertFalse(ok(read("local", "/v1/calls", "agent_id=other", true)).contains(trace));
        assertTrue(ok(read("local", "/v1/calls", "q=TurnReplyExample", true)).contains(trace));
        assertFalse(overview.toString().contains("TurnQueryExample"));
        assertFalse(ok(read("other", "/v1/metrics/overview", "", true)).contains("agent-1"));
        assertFalse(ok(read("local", "/v1/traces", "missing_agent=true", true)).contains(trace));
    }

    @Test
    void signedRootIsSearchableOnlyByWorkbenchMembersOfItsWorkspace() throws Exception {
        String data = envelope();
        ok(ingest(data).header(SIGNATURE, signature(data)));
        String detail = "/v1/traces/" + trace;
        String visible = ok(read("local", detail, "", true));
        assertTrue(visible.contains("本轮 TurnQueryExample") && visible.contains("答复 TurnReplyExample"));
        assertFalse(visible.contains("person@example.org"));
        assertFalse(ok(read("local", detail, "", false)).contains("TurnQueryExample"));
        assertFalse(ok(get(detail).header("Authorization", "Bearer " + TOKEN)).contains("TurnReplyExample"));
        mvc.perform(read("other", detail, "", true)).andExpect(status().isNotFound());
        for (String query : new String[]{"q=TurnQueryExample", "q=TurnReplyExample"}) {
            assertTrue(ok(read("local", "/v1/traces", query, true)).contains(trace));
            assertFalse(ok(read("local", "/v1/traces", query, false)).contains(trace));
            assertFalse(ok(read("other", "/v1/traces", query, true)).contains(trace));
        }
        assertFalse(ok(read("local", "/v1/traces", "q=person", true)).contains(trace));
    }

    @Test
    void masksCredentialsAndSplitPhoneNumbersAgainBeforePersisting() throws Exception {
        String data = envelope().replace("本轮 TurnQueryExample person@example.org", "验证码是 X123456Z")
                .replace("答复 TurnReplyExample", "联系 +86 138-1234-5678");
        ok(ingest(data).header(SIGNATURE, signature(data)));
        String text = ok(read("local", "/v1/traces/" + trace, "", true));
        assertFalse(text.contains("X123456Z"));
        assertFalse(text.contains("138-1234-5678"));
        assertTrue(text.contains("联系 [REDACTED_CN_MOBILE]"));
        assertFalse(ok(read("local", "/v1/traces", "q=X123456Z", true)).contains(trace));
    }

    @Test
    void rejectsUnsignedModifiedOrUnboundBodyAndNeverAcceptsPartialReplies() throws Exception {
        String data = envelope();
        mvc.perform(ingest(data)).andExpect(status().is(422));
        mvc.perform(ingest(data + " ").header(SIGNATURE, signature(data))).andExpect(status().isUnauthorized());
        for (String invalid : new String[]{data.replace(trace, "0".repeat(32)),
                data.replace("succeeded", "failed").replace("\"ok\"", "\"error\""),
                data.replace("\"query\":", "\"query\":\"other\",\"query\":"),
                data.replace("\"reply\":", "\"reasoning\":")}) {
            mvc.perform(ingest(invalid).header(SIGNATURE, signature(invalid))).andExpect(status().is(422));
        }
        mvc.perform(read("local", "/v1/traces/" + trace, "", true)).andExpect(status().isNotFound());
    }
}
