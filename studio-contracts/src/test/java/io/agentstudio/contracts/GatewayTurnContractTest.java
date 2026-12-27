package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class GatewayTurnContractTest {
    @Test
    void messagesAndRejectionsFollowTheSharedContract() throws Exception {
        try (var file = getClass().getResourceAsStream("/fixtures/gateway-turn-v1.json")) {
            var data = new ObjectMapper().readTree(file);
            for (var sample : data.required("valid")) assertTrue(GatewayTurnProtocol.validCommand(sample));
            for (var sample : data.required("invalid")) assertFalse(GatewayTurnProtocol.validCommand(sample));
            for (var sample : data.required("rejected").required("valid")) {
                assertTrue(GatewayTurnProtocol.rejectionStatus(sample) > 0);
                assertEquals(sample, GatewayTurnProtocol.rejection(sample.get("code").textValue()));
            }
            for (var sample : data.required("rejected").required("invalid"))
                assertEquals(0, GatewayTurnProtocol.rejectionStatus(sample));
        }
    }
}
