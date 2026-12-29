package io.agentstudio.observability.security;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.observability.config.ObservabilityProperties;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class TurnSignatureTest {
    private static final String PROXY = "not-a-credential-interop-test-vector";
    private static final String TURN = "not-a-credential-workbench-turn-vector";
    private static final String TOKEN = "test-ingest-token";
    private static final byte[] BODY =
            "{\"spans\":[{\"turn_preview\":{\"query\":\"示例提问\"}}]}".getBytes(UTF_8);
    // Shared with the platform TurnAccessTest. This fixture uses a local/local ingest binding.
    private static final String INGEST_SIGNATURE =
            "06b7acee6deb3e35966cfbbf3d1b5175aac5adf1ca527235669b046761d09b40";

    private static ObservabilityProperties settings(String turnSecret) {
        var properties = new ObservabilityProperties();
        properties.setEnv("test");
        properties.setPrincipalsFile("");
        properties.setIngestTokenSha256(ScopeSecurityFilter.sha256Hex(TOKEN));
        properties.setProxySecret(PROXY);
        properties.setTurnSecret(turnSecret);
        return properties;
    }

    private static MockHttpServletRequest signedRead(String turnKey) {
        var request = new MockHttpServletRequest("GET", "/v1/traces");
        String ts = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String query = "q=%E6%B5%8B%E8%AF%95";
        request.setQueryString(query);
        request.addHeader("X-Studio-Tenant", "t");
        request.addHeader("X-Studio-Workspace", "w");
        request.addHeader("X-Studio-Subject", "subject");
        request.addHeader("X-Studio-Timestamp", ts);
        request.addHeader("X-Studio-Nonce", nonce);
        String canonical = String.join("\n", "GET", "/v1/traces", query, "t", "w", "subject", ts, nonce);
        request.addHeader("X-Studio-Signature", ScopeSecurityFilter.hmacSha256Hex(
                PROXY.getBytes(UTF_8), "studio-obs-v1\n" + canonical));
        if (turnKey != null) {
            request.addHeader(TurnAccess.HEADER, ScopeSecurityFilter.hmacSha256Hex(
                    turnKey.getBytes(UTF_8), "studio-obs-turn-v1\n" + canonical));
        }
        return request;
    }

    private static void assertRejected(ScopeSecurityFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Invalid credentials reached the endpoint"));
        assertEquals(401, response.getStatus());
        assertThrows(IllegalStateException.class, RequestScope::current);
    }

    @Test
    void onlyWorkbenchSignedReadCanViewTurns() throws Exception {
        var properties = settings(TURN);
        properties.setIngestTokenPermissions("read");
        var filter = new ScopeSecurityFilter(properties, new ObjectMapper());
        var workbench = signedRead(TURN);
        var response = new MockHttpServletResponse();
        filter.doFilter(workbench, response, (req, res) -> {
            assertTrue(RequestScope.current().canReadTurns());
            assertFalse(RequestScope.current().hasPermission("ingest"));
            assertFalse(RequestScope.current().hasPermission("admin"));
        });
        assertEquals("1", response.getHeader("X-Studio-Read-Only"));
        assertThrows(IllegalStateException.class, RequestScope::current);
        assertRejected(filter, workbench);
        var service = new MockHttpServletRequest("GET", "/v1/traces");
        service.addHeader("Authorization", "Bearer " + TOKEN);
        for (var request : java.util.List.of(signedRead(null), service)) {
            var result = new MockHttpServletResponse();
            filter.doFilter(request, result, (req, res) -> assertFalse(RequestScope.current().canReadTurns()));
            assertEquals(200, result.getStatus());
        }
        service.addHeader(TurnAccess.HEADER, workbench.getHeader(TurnAccess.HEADER));
        assertRejected(filter, service);
    }

    @Test
    void turnSignatureMustBeUniqueAndBoundToTheSameSignedRequest() throws Exception {
        var filter = new ScopeSecurityFilter(settings(TURN), new ObjectMapper());
        var duplicate = signedRead(TURN);
        duplicate.addHeader(TurnAccess.HEADER, duplicate.getHeader(TurnAccess.HEADER));
        assertRejected(filter, duplicate);
        var swapped = signedRead(null);
        swapped.addHeader(TurnAccess.HEADER, signedRead(TURN).getHeader(TurnAccess.HEADER));
        assertRejected(filter, swapped);
        assertRejected(filter, signedRead(PROXY));
        assertRejected(new ScopeSecurityFilter(settings(""), new ObjectMapper()), signedRead(TURN));
        var local = settings(TURN);
        local.setProxySecret("");
        local.setIngestTokenSha256("");
        var unsignedLocal = new ScopeSecurityFilter(local, new ObjectMapper());
        assertRejected(unsignedLocal, signedRead(TURN));
    }

    @Test
    void turnIngestRequiresBearerAndTheExactSignedBytes() throws Exception {
        var properties = settings(TURN);
        var filter = new ScopeSecurityFilter(properties, new ObjectMapper());
        var request = new MockHttpServletRequest("POST", "/v1/spans");
        request.addHeader(TurnAccess.HEADER, INGEST_SIGNATURE);
        assertRejected(filter, request);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            assertEquals(java.util.Set.of("ingest"), RequestScope.current().permissions());
            assertFalse(RequestScope.current().canReadTurns());
            assertTrue(TurnAccess.verifyIngest(properties, request, BODY));
            assertThrows(ResponseStatusException.class,
                    () -> TurnAccess.verifyIngest(properties, request, "{}".getBytes(UTF_8)));
            request.addHeader(TurnAccess.HEADER, INGEST_SIGNATURE);
            assertThrows(ResponseStatusException.class, () -> TurnAccess.verifyIngest(properties, request, BODY));
            request.removeHeader(TurnAccess.HEADER);
            assertFalse(TurnAccess.verifyIngest(properties, request, BODY));
        });
        assertEquals(200, response.getStatus());
    }

    @Test
    void rejectWeakOrSharedKeysWithoutLeakingValues() {
        for (String key : java.util.List.of("short", " " + PROXY)) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> new ScopeSecurityFilter(settings(key), new ObjectMapper()));
            assertFalse(failure.getMessage().contains(key.strip()));
        }
        assertFalse(settings(TURN).toString().contains(TURN));
    }
}
