package io.agentstudio.platform.execution;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** The gateway can split a page by bytes or count. Only its continuation header advances a read. */
final class GatewayEventHistory {
    static final String NEXT = "X-Studio-Next-After";
    static final int MAX_BYTES = 32 * 1024 * 1024;
    static final int MAX_PAGES = 128;
    static final int MAX_EVENTS = 10_000;
    private static final long BUDGET = TimeUnit.SECONDS.toNanos(30);

    @FunctionalInterface
    interface Fetch {
        Page get(String cursor, int bytesLeft, Duration timeout) throws Exception;
    }

    record Page(byte[] body, List<String> next) {}

    private GatewayEventHistory() {}

    static ArrayNode read(String after, boolean runtime, Fetch fetch) throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}")) throw new Failure(400, "INVALID_CURSOR");
        var history = ConfigurationStore.JSON.createArrayNode();
        var reader = ConfigurationStore.JSON.reader()
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        long deadline = System.nanoTime() + BUDGET;
        int bytesLeft = MAX_BYTES;
        for (int index = 0; index < MAX_PAGES; index++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new Failure(504, "OFFICIAL_EVENT_HISTORY_TIMEOUT");
            var page = fetch.get(after, bytesLeft, Duration.ofNanos(remaining));
            bytesLeft -= page.body.length;
            if (bytesLeft < 0) throw limit();
            ArrayNode events;
            try {
                var body = reader.readTree(page.body);
                var items = runtime ? body : body.path("events");
                if (!(items instanceof ArrayNode array)) throw invalid();
                events = array;
            } catch (IOException malformed) {
                throw invalid();
            }
            if (history.size() + events.size() > MAX_EVENTS) throw limit();
            if (events.isEmpty() && (index > 0 || !page.next.isEmpty())) throw invalid();
            long last = Long.parseLong(after);
            for (var event : events) {
                var seq = event.path("seq");
                if (!(seq.isTextual() || seq.isIntegralNumber())
                        || !seq.asText().matches("[1-9][0-9]{0,17}")) throw invalid();
                long value = Long.parseLong(seq.asText());
                // Runtime transcripts omit deltas. A gap is legitimate, a repeated sequence is not.
                if (value <= last) throw invalid();
                last = value;
            }
            history.addAll(events);
            if (page.next.isEmpty()) return history;
            after = Long.toString(last);
            if (page.next.size() != 1 || !after.equals(page.next.get(0))) throw invalid();
            if (history.size() == MAX_EVENTS || bytesLeft == 0) throw limit();
        }
        throw limit();
    }

    static Failure limit() {
        return new Failure(502, "OFFICIAL_EVENT_HISTORY_LIMIT");
    }

    private static Failure invalid() {
        return new Failure(502, "OFFICIAL_EVENT_PAGE_INVALID");
    }
}
