package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventDeliveryTest {
    @Test
    void appendDuringReplayCannotOvertakeHistoryOrDuplicateASequence() throws Exception {
        var log = new InMemoryEventStore();
        Runnable send = () -> log.emit("s", "test", null, null, null, null);
        send.run();
        send.run();
        send.run();
        var seen = new ArrayList<Long>();
        try (var subscription = log.subscribe("s", 1, event -> {
            seen.add(event.seq());
            if (event.seq() == 2) send.run();
        })) {
            send.run();
        }
        send.run();
        assertEquals(List.of(2L, 3L, 4L, 5L), seen);
    }
}
