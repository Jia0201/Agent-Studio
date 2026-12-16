package io.agentstudio.eval.security;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.Headers;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

class TrustedEvaluationPeerTest {
    @Test
    void productionScopesRequireAnExplicitServerPeerAndNoAmbiguity() throws Exception {
        var expected = "a".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> new EvalAccessGuard("", true, ""));
        assertThrows(IllegalArgumentException.class, () -> new EvalAccessGuard(expected, true, "*"));
        var guard = new EvalAccessGuard(expected, true, "192.0.2.20");
        var headers = new Headers();
        var proxy = InetAddress.getByName("192.0.2.20");
        headers.add("X-Studio-Tenant-Id", "t");
        headers.add("X-Studio-User-Id", "u");
        assertFalse(guard.trusted(proxy, headers));
        headers.add("X-Studio-Space-Id", "space");
        assertTrue(guard.trusted(proxy, headers));
        headers.add("X-Forwarded-For", "192.0.2.20");
        assertFalse(guard.trusted(InetAddress.getByName("192.0.2.21"), headers));
        headers.add("Origin", "http://localhost:5180");
        assertFalse(guard.trusted(proxy, headers));
        headers.remove("Origin");
        headers.add("X-Studio-Space-Id", "other");
        assertFalse(guard.trusted(proxy, headers));
    }
}
