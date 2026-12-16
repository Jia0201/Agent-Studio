package io.agentstudio.platform.persistence;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

class StudioIdsTest {
    @Test
    void sequenceHasTwelveBitsAndRejectsFrozenOrReversedTime() {
        var now = new AtomicLong(1780000000123L);
        var node = new StudioIds(711, now::get);
        long first = node.issue();
        assertEquals(711, (first >>> 12) & 1023);
        assertEquals(0, first & 4095);
        for (int i = 1; i <= 4095; i++) assertEquals(first + i, node.issue());
        assertThrows(IllegalStateException.class, node::issue);
        now.incrementAndGet();
        assertEquals(first + (1L << 22), node.issue());
        now.decrementAndGet();
        assertThrows(IllegalStateException.class, node::issue);
    }

    @Test
    void simultaneousCallersAndWorkersAreDistinct() {
        var a = new StudioIds(1, () -> 1780000000123L);
        var b = new StudioIds(1023, () -> 1780000000123L);
        var ids = ConcurrentHashMap.<Long>newKeySet();
        IntStream.range(0, 4096)
                .parallel()
                .forEach(
                        i -> {
                            ids.add(a.issue());
                            ids.add(b.issue());
                        });
        assertEquals(8192, ids.size());
    }
}
