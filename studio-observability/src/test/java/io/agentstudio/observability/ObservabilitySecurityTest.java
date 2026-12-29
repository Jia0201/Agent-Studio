package io.agentstudio.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.persistence.IsolatedObservationDatabase;
import io.agentstudio.observability.security.RequestScope;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import io.agentstudio.observability.service.ObservabilityIngestService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@TestPropertySource(properties = {
        "studio.obs.env=test",
        "studio.obs.verify-schema=true",
        "studio.obs.db.max-page-size=17",
        "studio.obs.db.max-search-scan=100",
        "studio.obs.proxy-secret=0123456789abcdef0123456789abcdef0123456789abcdef"
})
class ObservabilitySecurityTest extends IsolatedObservationDatabase {
    private static final String PROXY_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String COLLECTOR = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void collector(DynamicPropertyRegistry properties) {
        properties.add("studio.obs.ingest-token-sha256", () -> ScopeSecurityFilter.sha256Hex(COLLECTOR));
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ScopeSecurityFilter scopeSecurityFilter;

    @Autowired
    private ObservabilityIngestService ingest;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(scopeSecurityFilter)
                .build();
    }

    @Test
    void defaultCollectorCanWriteOtlpJsonButCannotReadOrAdministerAlerts() throws Exception {
        String bearer = "Bearer " + COLLECTOR;
        mvc.perform(post("/v1/traces").header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"resourceSpans":[{"scopeSpans":[{"spans":[{
                              "traceId":"0123456789abcdef0123456789abcdef","spanId":"1234567890abcdef",
                              "name":"collector-test","startTimeUnixNano":"1000000","endTimeUnixNano":"2000000"
                            }]}]}]}
                            """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ingested.spans").value(1));
        for (String path : List.of("/v1/agents", "/v1/calls", "/v1/traces", "/v1/alerts")) {
            mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isForbidden());
        }
    }

    private ResultActions tracePage(String query) throws Exception {
        return readPage("/v1/traces", query);
    }

    private ResultActions readPage(String path, String query) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String msg = String.join("\n", "studio-obs-v1", "GET", path, query,
                "tenant-alpha", "ws-pages", "user-42", ts, nonce);
        return mvc.perform(get(path + (query.isEmpty() ? "" : "?" + query))
                .header("X-Studio-Tenant", "tenant-alpha")
                .header("X-Studio-Workspace", "ws-pages")
                .header("X-Studio-Subject", "user-42")
                .header("X-Studio-Timestamp", ts)
                .header("X-Studio-Nonce", nonce)
                .header("X-Studio-Signature", ScopeSecurityFilter.hmacSha256Hex(
                        PROXY_SECRET.getBytes(StandardCharsets.UTF_8), msg)));
    }

    @Test
    void pagesFilteredTracesAcrossDatabaseBatchesAndCountsOnlyTheSearchWindow() throws Exception {
        var spans = new ArrayList<SpanData>();
        for (int i = 1; i <= 104; i++) {
            var span = new SpanData();
            span.traceId = "trace-%03d".formatted(i);
            span.spanId = "span-" + i;
            span.serviceName = i <= 76 ? "orders" : "support";
            span.name = "lookup";
            if (i <= 100) {
                span.agentId = "agent-" + (i % 20);
                span.agentName = "Store " + (i % 20);
            }
            span.startTimeMs = 1_700_000_000_000L;
            span.endTimeMs = span.startTimeMs + 10;
            spans.add(span);
        }
        RequestScope.bind(new RequestScope("tenant-alpha", "ws-pages", "collector", Set.of("ingest"), false));
        try {
            ingest.ingest(spans, List.of(), List.of(), List.of());
        } finally {
            RequestScope.clear();
        }
        readPage("/v1/agents", "limit=12").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(21)).andExpect(jsonPath("$.items.length()").value(12))
                .andExpect(jsonPath("$.items[0].calls").value(4))
                .andExpect(jsonPath("$.items[1].agent_id").value("agent-0"));
        readPage("/v1/agents", "limit=12&offset=12").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(21)).andExpect(jsonPath("$.items.length()").value(9))
                .andExpect(jsonPath("$.items[8].agent_id").value("agent-9"));
        readPage("/v1/agents", "limit=12&offset=24").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(21)).andExpect(jsonPath("$.items.length()").value(0));
        readPage("/v1/agents", "q=STORE&limit=1").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(20)).andExpect(jsonPath("$.items[0].calls").value(5));
        readPage("/v1/agents", "q=agent-9&limit=12").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].agent_id").value("agent-9"));
        readPage("/v1/calls", "agent_id=agent-1&missing_agent=true").andExpect(status().is(422));
        readPage("/v1/calls", "agent_id=agent-1&limit=2&offset=2").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(5)).andExpect(jsonPath("$.items[0].trace_id").value("trace-041"));
        readPage("/v1/calls", "missing_agent=true").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(4));
        tracePage("").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(104))
                .andExpect(jsonPath("$.items.length()").value(50)).andExpect(jsonPath("$.offset").value(0));
        tracePage("service=orders&limit=48&offset=48").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(76)).andExpect(jsonPath("$.items.length()").value(28))
                .andExpect(jsonPath("$.items[0].trace_id").value("trace-028"))
                .andExpect(jsonPath("$.items[27].trace_id").value("trace-001"));
        tracePage("service=orders&limit=12&offset=72").andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4)).andExpect(jsonPath("$.limit").value(12))
                .andExpect(jsonPath("$.offset").value(72));
        tracePage("service=orders&limit=12&offset=76").andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.total").value(76));
        // The last scan is 15 rows, starting at offset 85. Only 72 orders are in the latest 100.
        tracePage("q=orders&limit=12&offset=70").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(72)).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].trace_id").value("trace-006"))
                .andExpect(jsonPath("$.items[1].trace_id").value("trace-005"));
    }

    @Test
    void rejectsInvalidTracePaginationRatherThanReturningAnotherPage() throws Exception {
        for (String query : List.of("limit=0", "limit=201", "offset=-1", "offset=2147483648",
                "limit=12&limit=48", "offset=", "limit=one")) {
            for (String path : List.of("/v1/agents", "/v1/calls", "/v1/traces")) {
                readPage(path, query).andExpect(status().is(422))
                        .andExpect(jsonPath("$.detail").value("INVALID_TRACE_PAGE"));
            }
        }
    }

    @Test
    void rejectsUnsignedRequestAndAcceptsSignedReadAndBlocksNonceReplay() throws Exception {
        // Unsigned request must be rejected with 401
        for (String path : List.of("/v1/agents", "/v1/calls", "/v1/traces")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }

        // Signed read matching studio-platform-java ObservabilityClient protocol
        String tenant = "tenant-alpha";
        String workspace = "ws-01";
        String subject = "user-42";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String msg = String.join("\n",
                "studio-obs-v1", "GET", "/v1/traces", "limit=10", tenant, workspace, subject, ts, nonce);
        String sig = ScopeSecurityFilter.hmacSha256Hex(PROXY_SECRET.getBytes(StandardCharsets.UTF_8), msg);

        MvcResult ok = mvc.perform(get("/v1/traces?limit=10")
                        .header("X-Studio-Tenant", tenant)
                        .header("X-Studio-Workspace", workspace)
                        .header("X-Studio-Subject", subject)
                        .header("X-Studio-Timestamp", ts)
                        .header("X-Studio-Nonce", nonce)
                        .header("X-Studio-Signature", sig))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(tenant, ok.getResponse().getHeader("X-Studio-Tenant"));
        assertEquals(workspace, ok.getResponse().getHeader("X-Studio-Workspace"));
        assertEquals("1", ok.getResponse().getHeader("X-Studio-Read-Only"));
        assertTrue(String.valueOf(ok.getResponse().getHeader("Cache-Control")).contains("no-store"));

        // Replaying the exact same nonce must fail with 401
        mvc.perform(get("/v1/traces?limit=10")
                        .header("X-Studio-Tenant", tenant)
                        .header("X-Studio-Workspace", workspace)
                        .header("X-Studio-Subject", subject)
                        .header("X-Studio-Timestamp", ts)
                        .header("X-Studio-Nonce", nonce)
                        .header("X-Studio-Signature", sig))
                .andExpect(status().isUnauthorized());

        // Signed read cannot access admin alerts endpoint (403)
        String alertNonce = UUID.randomUUID().toString();
        String alertMsg = String.join("\n",
                "studio-obs-v1", "GET", "/v1/alerts", "", tenant, workspace, subject, ts, alertNonce);
        String alertSig = ScopeSecurityFilter.hmacSha256Hex(PROXY_SECRET.getBytes(StandardCharsets.UTF_8), alertMsg);
        MvcResult forbidden = mvc.perform(get("/v1/alerts")
                        .header("X-Studio-Tenant", tenant)
                        .header("X-Studio-Workspace", workspace)
                        .header("X-Studio-Subject", subject)
                        .header("X-Studio-Timestamp", ts)
                        .header("X-Studio-Nonce", alertNonce)
                        .header("X-Studio-Signature", alertSig))
                .andExpect(status().isForbidden())
                .andReturn();
        assertFalse(forbidden.getResponse().getContentAsString().contains(PROXY_SECRET));
    }
}
