package io.agentstudio.platform.channels;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class AgentKeyRateLimitTest {
    @Test
    void countsAcceptedRequestsPerKeyAndResetsAtTheNextSecond() {
        var time = new AtomicLong(1_001);
        var requests = new AgentKeyRateLimit(time::get);
        for (int i = 0; i < 30; i++) assertTrue(requests.admit("first", 30));
        time.set(1_999);
        assertFalse(requests.admit("first", 30));
        assertTrue(requests.admit("second", 30));
        time.set(2_000);
        assertTrue(requests.admit("first", 30));
    }

    @Test
    void changingTheLimitDoesNotResetOrOverrunTheSharedBudget() {
        var requests = new AgentKeyRateLimit(() -> 1_000);
        assertEquals(30, admitted(requests, 30));
        assertEquals(10, admitted(requests, 40));
        assertEquals(0, admitted(requests, 30));
        assertEquals(10, admitted(requests, 50));
    }

    @Test
    void idleBudgetExpiresWithoutEvictingALiveKey() {
        var time = new AtomicLong(1001);
        var settings = new io.agentstudio.platform.config.ExternalStreamSettings(1000, 1, 1, 1, 2);
        var requests = new AgentKeyRateLimit(time::get, settings);
        assertTrue(requests.admit("a", 1));
        assertFalse(requests.admit("b", 1));
        assertFalse(requests.admit("a", 1));
        time.addAndGet(3000);
        assertTrue(requests.admit("b", 1));
    }

    @Test
    void nextSecondUsesTheUpdatedAllowanceInFull() {
        var time = new AtomicLong(1001);
        var requests = new AgentKeyRateLimit(time::get);
        assertEquals(50, admitted(requests, 50));
        assertEquals(0, admitted(requests, 10));
        time.set(2000);
        assertEquals(10, admitted(requests, 10));
        assertEquals(30, admitted(requests, 40));
    }

    private static long admitted(AgentKeyRateLimit requests, int limit) {
        return IntStream.range(0, 128).parallel().filter(i -> requests.admit("key", limit)).count();
    }
}
