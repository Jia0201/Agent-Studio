package io.agentstudio.platform.observability;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

class TurnAccessTest {
    private static final String PROXY = "not-a-credential-interop-test-vector";
    private static final String TURN = "not-a-credential-workbench-turn-vector";
    private static final byte[] BODY =
            "{\"spans\":[{\"turn_preview\":{\"query\":\"示例提问\"}}]}".getBytes(UTF_8);

    private static PlatformConfiguration config(String turn) {
        return new PlatformConfiguration(
                Map.of(
                        "STUDIO_OBS_URL", "http://127.0.0.1:8080",
                        "STUDIO_OBS_PROXY_SECRET", PROXY,
                        "STUDIO_OBS_TURN_SECRET", turn));
    }

    @Test
    void signingTheSameRoutePreservesV1AndUsesAnIndependentTurnKey() {
        var route = URI.create("/v1/traces?q=%E6%99%BA%E8%83%BD%20Agent%2B&offset=0&limit=10");
        var scope = new WorkspacePrincipal("tenant-01", "space-02", "user-03");
        var nonce = UUID.fromString("338f4ac4-2065-4554-81d0-777c794f0de1");
        var plain = new ObservabilityClient(config("")).sign(route, scope, 1798800000L, nonce);
        var workbench = new ObservabilityClient(config(TURN)).sign(route, scope, 1798800000L, nonce);
        assertEquals(plain.headers().allValues("X-Studio-Signature"),
                workbench.headers().allValues("X-Studio-Signature"));
        assertTrue(plain.headers().allValues(TurnAccess.HEADER).isEmpty());
        assertEquals(
                "4b5d02435517daf919f2f587ae9dd7f621cd455e0d7e175709ccce1da937ffc6",
                workbench.headers().firstValue(TurnAccess.HEADER).orElseThrow());
    }

    @Test
    void ingestBindsWorkspaceAndExactBodyBytes() {
        var turns = TurnAccess.from(config(TURN));
        assertTrue(turns.enabled());
        String signature = turns.signIngest("local", "local", BODY);
        assertEquals("06b7acee6deb3e35966cfbbf3d1b5175aac5adf1ca527235669b046761d09b40", signature);
        assertNotEquals(signature, turns.signIngest("local", "other", BODY));
        assertNotEquals(signature, turns.signIngest("other", "local", BODY));
        assertNotEquals(signature, turns.signIngest("local", "local", "{}".getBytes(UTF_8)));
    }

    @Test
    void disabledOrInvalidKeysDoNotSign() {
        var turns = TurnAccess.from(new PlatformConfiguration(Map.of()));
        assertFalse(turns.enabled());
        assertThrows(IllegalStateException.class, () -> turns.signIngest("local", "local", BODY));
        assertThrows(IllegalArgumentException.class, () -> TurnAccess.from(config("short")));
        assertThrows(IllegalArgumentException.class, () -> TurnAccess.from(config(" " + PROXY)));
    }
}
