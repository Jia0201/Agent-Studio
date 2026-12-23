package io.agentstudio.agent.runtime.adk;

import com.google.adk.events.Event;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;

/**
 * One isolated ADK session per Runner. The caller owns the runtime journal transaction:
 * supply the last committed Session at admission, publish the resulting Session with the successful
 * terminal event, discard on failure. No per-event writes outside the run fence.
 */
final class JournalSessionService implements BaseSessionService {
    private Session current;

    JournalSessionService(Session committed) {
        current = committed;
    }

    private boolean matches(String app, String user, String id) {
        return current != null && app.equals(current.appName()) && user.equals(current.userId())
                && id.equals(current.id());
    }

    @Override public synchronized Single<Session> createSession(String app, String user,
            ConcurrentMap<String, Object> initial, String id) {
        if (current != null) return Single.error(new IllegalStateException("ADK session already bound"));
        current = Session.builder(id).appName(app).userId(user).state(initial)
                .lastUpdateTime(Instant.now()).build();
        return Single.just(current);
    }

    @Override public synchronized Maybe<Session> getSession(String app, String user, String id,
            Optional<GetSessionConfig> options) {
        if (!matches(app, user, id)) return Maybe.empty();
        if (options.isEmpty()) return Maybe.just(current);
        var filter = options.orElseThrow();
        List<Event> events = current.immutableEvents();
        if (filter.afterTimestamp().isPresent()) {
            long cutoff = filter.afterTimestamp().orElseThrow().toEpochMilli();
            events = events.stream().filter(e -> e.timestamp() > cutoff).toList();
        }
        int count = Math.max(0, filter.numRecentEvents().orElse(events.size()));
        return Maybe.just(Session.builder(current.sessionKey()).state(current.state())
                .events(events.subList(Math.max(0, events.size() - count), events.size()))
                .lastUpdateTime(current.lastUpdateTime()).build());
    }

    @Override public synchronized Single<Event> appendEvent(Session target, Event event) {
        if (current == null || target != current) return Single.error(new IllegalStateException("Unbound ADK session"));
        var appended = BaseSessionService.super.appendEvent(target, event);
        if (!event.partial().orElse(false)) current.lastUpdateTime(Instant.now());
        return appended;
    }

    @Override public synchronized Single<ListSessionsResponse> listSessions(String app, String user) {
        return Single.just(ListSessionsResponse.builder().sessions(current != null && matches(app, user, current.id())
                ? List.of(current) : List.of()).build());
    }

    @Override public synchronized Single<ListEventsResponse> listEvents(String app, String user, String id) {
        return Single.just(ListEventsResponse.builder().events(matches(app, user, id)
                ? current.immutableEvents() : List.of()).build());
    }

    @Override public synchronized Completable deleteSession(String app, String user, String id) {
        if (matches(app, user, id)) current = null;
        return Completable.complete();
    }
}
