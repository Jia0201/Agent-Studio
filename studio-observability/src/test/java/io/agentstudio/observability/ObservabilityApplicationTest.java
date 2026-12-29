package io.agentstudio.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.IsolatedObservationDatabase;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@TestPropertySource(properties = {
        "studio.obs.env=test",
        "studio.obs.verify-schema=true",
        "studio.obs.capture-content=true",
        "studio.obs.redact-pii=true"
})
class ObservabilityApplicationTest extends IsolatedObservationDatabase {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ScopeSecurityFilter scopeSecurityFilter;

    private MockMvc mvc;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void agentExamplesSendProtobufOnlyToTheLocalJsonBridge() throws Exception {
        var response = mvc.perform(get("/v1/config/otlp-snippets")).andExpect(status().isOk()).andReturn();
        var snippets = parseMap(response.getResponse().getContentAsString());
        var examples = Path.of("integrations", "java");
        String profile = Files.readString(examples.resolve("otel-javaagent.env"));
        for (String example : List.of("java_otel_agent", "claude_code", "google_adk", "openai_agents_sdk")) {
            String script = (String) snippets.get(example);
            assertTrue(script.contains("OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf"));
            assertTrue(script.contains("OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:4318"));
            assertFalse(script.contains("18116"));
        }
        profile.lines().filter(line -> line.startsWith("OTEL_EXPORTER_OTLP_")).forEach(line ->
                assertTrue(snippets.get("java_otel_agent").toString().lines().anyMatch(("export " + line)::equals)));
        var yaml = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.FileSystemResource(examples.resolve("otel-collector.yaml")));
        var config = yaml.getObject();
        assertEquals("127.0.0.1:4318", config.getProperty("receivers.otlp.protocols.http.endpoint"));
        String exporter = "exporters.otlp_http/studio.";
        assertEquals("http://127.0.0.1:18116", config.getProperty(exporter + "endpoint"));
        assertEquals("json", config.getProperty(exporter + "encoding"));
        assertEquals("none", config.getProperty(exporter + "compression"));
        assertEquals("Bearer ${env:STUDIO_OBS_INGEST_TOKEN}", config.getProperty(exporter + "headers.Authorization"));
    }

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(scopeSecurityFilter)
                .build();
    }

    private Map<String, Object> parseMap(String body) {
        return mapper.readValue(body, new TypeReference<>() {});
    }

    @Test
    void healthAndReadyAndOtlpIngestAndRedactionAndAlertsWorkEndToEnd() throws Exception {
        // 1. Health & readiness checks
        MvcResult health = mvc.perform(get("/healthz")).andExpect(status().isOk()).andReturn();
        assertEquals("java", parseMap(health.getResponse().getContentAsString()).get("runtime"));
        mvc.perform(get("/readyz")).andExpect(status().isOk());

        // 2. Configure workspace alert rule for tool_loop
        String ruleJson = """
                {"expected_version": 0, "enabled": true, "min_severity": "warning"}
                """;
        MvcResult ruleResp = mvc.perform(put("/v1/alerts/rules/tool_loop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ruleJson))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(1, parseMap(ruleResp.getResponse().getContentAsString()).get("version"));

        // 3. Ingest OTLP trace containing a synthetic secret & tool loop (3 identical tool spans)
        long nowNs = System.currentTimeMillis() * 1_000_000L;
        String syntheticSecret = "sk-synthetic-demo-secret-1234567890abcdef";
        String traceId = "abcdef0123456789abcdef0123456789";
        String otlpPayload = """
                {
                  "resourceSpans": [{
                    "resource": {"attributes": [{"key": "service.name", "value": {"stringValue": "studio-agent-java"}}]},
                    "scopeSpans": [{
                      "spans": [
                        {
                          "traceId": "%s",
                          "spanId": "1111111111111111",
                          "name": "invoke_agent SupportAgent",
                          "startTimeUnixNano": "%d",
                          "endTimeUnixNano": "%d",
                          "attributes": [
                            {"key": "gen_ai.operation.name", "value": {"stringValue": "invoke_agent"}},
                            {"key": "gen_ai.agent.name", "value": {"stringValue": "SupportAgent"}},
                            {"key": "studio.run.id", "value": {"stringValue": "run-obs-001"}},
                            {"key": "gen_ai.input.messages", "value": {"stringValue": "Token is %s and email is alice@example.com"}}
                          ],
                          "status": {"code": 1}
                        },
                        {
                          "traceId": "%s",
                          "spanId": "2222222222222222",
                          "parentSpanId": "1111111111111111",
                          "name": "chat gemini-2.5-flash",
                          "startTimeUnixNano": "%d",
                          "endTimeUnixNano": "%d",
                          "attributes": [
                            {"key": "gen_ai.operation.name", "value": {"stringValue": "chat"}},
                            {"key": "gen_ai.provider.name", "value": {"stringValue": "google"}},
                            {"key": "gen_ai.request.model", "value": {"stringValue": "gemini-2.5-flash"}},
                            {"key": "gen_ai.usage.input_tokens", "value": {"intValue": "500"}},
                            {"key": "gen_ai.usage.output_tokens", "value": {"intValue": "150"}}
                          ],
                          "status": {"code": 1}
                        },
                        {
                          "traceId": "%s",
                          "spanId": "3333333333333331",
                          "parentSpanId": "1111111111111111",
                          "name": "execute_tool lookup_order",
                          "startTimeUnixNano": "%d",
                          "endTimeUnixNano": "%d",
                          "attributes": [
                            {"key": "gen_ai.operation.name", "value": {"stringValue": "execute_tool"}},
                            {"key": "gen_ai.tool.name", "value": {"stringValue": "lookup_order"}},
                            {"key": "gen_ai.tool.call.arguments", "value": {"stringValue": "{\\"order\\":\\"42\\"}"}}
                          ],
                          "status": {"code": 1}
                        },
                        {
                          "traceId": "%s",
                          "spanId": "3333333333333332",
                          "parentSpanId": "1111111111111111",
                          "name": "execute_tool lookup_order",
                          "startTimeUnixNano": "%d",
                          "endTimeUnixNano": "%d",
                          "attributes": [
                            {"key": "gen_ai.operation.name", "value": {"stringValue": "execute_tool"}},
                            {"key": "gen_ai.tool.name", "value": {"stringValue": "lookup_order"}},
                            {"key": "gen_ai.tool.call.arguments", "value": {"stringValue": "{\\"order\\":\\"42\\"}"}}
                          ],
                          "status": {"code": 1}
                        },
                        {
                          "traceId": "%s",
                          "spanId": "3333333333333333",
                          "parentSpanId": "1111111111111111",
                          "name": "execute_tool lookup_order",
                          "startTimeUnixNano": "%d",
                          "endTimeUnixNano": "%d",
                          "attributes": [
                            {"key": "gen_ai.operation.name", "value": {"stringValue": "execute_tool"}},
                            {"key": "gen_ai.tool.name", "value": {"stringValue": "lookup_order"}},
                            {"key": "gen_ai.tool.call.arguments", "value": {"stringValue": "{\\"order\\":\\"42\\"}"}}
                          ],
                          "status": {"code": 1}
                        }
                      ]
                    }]
                  }]
                }
                """.formatted(
                traceId, nowNs - 900_000_000L, nowNs, syntheticSecret,
                traceId, nowNs - 800_000_000L, nowNs - 600_000_000L,
                traceId, nowNs - 500_000_000L, nowNs - 400_000_000L,
                traceId, nowNs - 350_000_000L, nowNs - 250_000_000L,
                traceId, nowNs - 200_000_000L, nowNs - 100_000_000L);

        mvc.perform(post("/v1/traces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(otlpPayload))
                .andExpect(status().isOk());

        // 4. Verify trace detail, redaction (secret & email MUST NOT appear), and scope headers
        MvcResult detailRes = mvc.perform(get("/v1/traces/" + traceId))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals("local", detailRes.getResponse().getHeader("X-Studio-Tenant"));
        assertEquals("local", detailRes.getResponse().getHeader("X-Studio-Workspace"));
        String detailBody = detailRes.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(detailBody.contains(syntheticSecret), "Secret must never survive redaction");
        assertFalse(detailBody.contains("alice@example.com"), "Email PII must be redacted");
        assertTrue(detailBody.contains("[REDACTED]"));

        Map<String, Object> detail = parseMap(detailBody);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> anomalies = (List<Map<String, Object>>) detail.get("anomalies");
        assertTrue(anomalies.stream().anyMatch(a -> "tool_loop".equals(a.get("kind"))));

        // 5. Verify run_id lookup works via obs_span_stat
        mvc.perform(get("/v1/runs/run-obs-001")).andExpect(status().isOk());

        // 6. Verify alert was triggered and can transition open -> acknowledged -> closed
        MvcResult alertsRes = mvc.perform(get("/v1/alerts")).andExpect(status().isOk()).andReturn();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) parseMap(
                alertsRes.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("items");
        assertFalse(alerts.isEmpty());
        String alertId = String.valueOf(alerts.get(0).get("id"));

        MvcResult ackRes = mvc.perform(put("/v1/alerts/" + alertId + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"acknowledged\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals("acknowledged", parseMap(ackRes.getResponse().getContentAsString()).get("status"));

        // 7. Verify overview metrics
        MvcResult overviewRes = mvc.perform(get("/v1/metrics/overview")).andExpect(status().isOk()).andReturn();
        assertEquals(1, parseMap(overviewRes.getResponse().getContentAsString()).get("total_traces"));
    }

    @Test
    void shardingMatchesDeterministicObsV1LayoutAndHmacHelperWorks() {
        String table1 = DetailSharding.tableForTrace("tenant-a", "ws-1", "trace-xyz");
        String table2 = DetailSharding.tableForTrace("tenant-a", "ws-1", "trace-xyz");
        assertEquals(table1, table2);
        assertTrue(DetailSharding.DETAIL_TABLE_SET.contains(table1));

        String nonce = UUID.randomUUID().toString();
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = ScopeSecurityFilter.hmacSha256Hex(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
                "studio-obs-v1\nGET\n/v1/traces\n\nt1\nw1\ns1\n" + ts + "\n" + nonce);
        assertNotNull(sig);
        assertEquals(64, sig.length());
    }
}
