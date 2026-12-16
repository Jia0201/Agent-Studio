package io.agentstudio.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentstudio.observability.persistence.IsolatedObservationDatabase;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@TestPropertySource(properties = {
        "studio.obs.env=test",
        "studio.obs.verify-schema=true",
        "studio.obs.proxy-secret=0123456789abcdef0123456789abcdef0123456789abcdef",
        "studio.obs.ingest-token-sha256=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
})
class ObservabilitySecurityTest extends IsolatedObservationDatabase {
    private static final String PROXY_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef";

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ScopeSecurityFilter scopeSecurityFilter;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(scopeSecurityFilter)
                .build();
    }

    @Test
    void rejectsUnsignedRequestAndAcceptsSignedReadAndBlocksNonceReplay() throws Exception {
        // Unsigned request must be rejected with 401
        mvc.perform(get("/v1/traces")).andExpect(status().isUnauthorized());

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
