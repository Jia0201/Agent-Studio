package io.agentstudio.agent.runtime.adk;

import static org.junit.jupiter.api.Assertions.*;

import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.sessions.Session;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class JournalSessionServiceTest {
    @Test
    void restoresReducedStateAndCompletedEventsOnlyForTheBoundSession() {
        var first = new JournalSessionService(null);
        var session = first.createSession("app", "user", new ConcurrentHashMap<>(), "id").blockingGet();
        var event = Event.builder().author("agent").invocationId("one")
                .actions(EventActions.builder().stateDelta(Map.of("order", "ready")).build());
        first.appendEvent(session, event.partial(true).build()).blockingGet();
        assertTrue(session.immutableEvents().isEmpty());
        assertFalse(session.state().containsKey("order"));
        first.appendEvent(session, event.partial(false).build()).blockingGet();
        var resumed = new JournalSessionService(Session.fromJson(session.toJson()));
        assertNull(resumed.getSession("app", "other", "id", Optional.empty()).blockingGet());
        assertNull(resumed.getSession("other", "user", "id", Optional.empty()).blockingGet());
        assertNull(resumed.getSession("app", "user", "other", Optional.empty()).blockingGet());
        var restored = resumed.getSession("app", "user", "id", Optional.empty()).blockingGet();
        assertEquals("ready", restored.state().get("order"));
        assertEquals(1, restored.immutableEvents().size());
        assertThrows(IllegalStateException.class, () -> resumed.appendEvent(session, event.build()).blockingGet());
    }
}
