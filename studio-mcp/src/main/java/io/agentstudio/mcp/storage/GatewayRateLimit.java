package io.agentstudio.mcp.storage;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.storage.McpMappers.RateLimitMapper;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.Map;
import java.util.function.UnaryOperator;

/** A single budget shared by test and production tools, including wrapped HTTP sources. */
public final class GatewayRateLimit {
    public static final int MAX_RATE = 1_000_000;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private static final Object FILE_LOCK = new Object();

    public record Policy(int revision, int requestsPerSecond) {
        public Policy {
            if (revision < 0 || requestsPerSecond < 0 || requestsPerSecond > MAX_RATE)
                throw new McpFailure("INVALID_MCP_RATE_LIMIT");
        }

        public Map<String, Object> snapshot() {
            return Map.of("revision", revision, "requestsPerSecond", requestsPerSecond,
                    "enabled", requestsPerSecond > 0);
        }
    }

    private record Window(Policy policy, long second, int used) {
        Window {
            if (policy == null || second < 0 || used < 0 || used > MAX_RATE)
                throw new McpFailure("MCP_POLICY_UNAVAILABLE");
        }
    }

    private final JdbcLedger ledger;
    private final Path journal;
    private final Clock clock;

    public GatewayRateLimit(JdbcLedger ledger, Path journal, Clock clock) {
        this.ledger = ledger;
        this.journal = journal;
        this.clock = clock;
    }

    public Policy current() {
        if (ledger == null) return local(window -> window).policy();
        return ledger.readOnly(session -> current(session.getMapper(RateLimitMapper.class)));
    }

    private static Policy current(RateLimitMapper mapper) {
        var policy = mapper.current();
        if (policy == null) throw new McpFailure("MCP_POLICY_UNAVAILABLE");
        return policy;
    }

    public Policy configure(int revision, int rate) {
        if (revision < 0 || revision == Integer.MAX_VALUE) throw new McpFailure("INVALID_MCP_RATE_LIMIT");
        var next = new Policy(revision + 1, rate);
        if (ledger != null) {
            ledger.transaction(session -> {
                if (session.getMapper(RateLimitMapper.class).configure(revision, next.revision(), rate) != 1)
                    throw new McpFailure("MCP_RATE_LIMIT_CONFLICT");
                return null;
            });
        } else {
            local(window -> {
                if (window.policy().revision() != revision) throw new McpFailure("MCP_RATE_LIMIT_CONFLICT");
                return new Window(next, window.second(), window.used());
            });
        }
        return next;
    }

    public void acquire() {
        if (ledger != null) {
            ledger.transaction(session -> {
                var mapper = session.getMapper(RateLimitMapper.class);
                if (mapper.admit() == 0 && current(mapper).requestsPerSecond() > 0)
                    throw new McpFailure("MCP_RATE_LIMITED");
                return null;
            });
            return;
        }
        local(window -> {
            int rate = window.policy().requestsPerSecond();
            if (rate == 0) return window;
            long now = clock.instant().getEpochSecond();
            int used = now == window.second() ? window.used() : 0;
            if (now < window.second() || used >= rate) throw new McpFailure("MCP_RATE_LIMITED");
            return new Window(window.policy(), now, used + 1);
        });
    }

    // Local development only. Lock a stable sidecar across processes, then atomically replace
    // the counter file. No file or database lock remains held while waiting on the upstream.
    private Window local(UnaryOperator<Window> change) {
        synchronized (FILE_LOCK) {
            var path = journal.resolve("rate-limit.json");
            try (var channel = FileChannel.open(journal.resolve("rate-limit.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    var ignored = channel.lock()) {
                if (Files.isSymbolicLink(path)) throw new McpFailure("MCP_POLICY_UNAVAILABLE");
                var state = Files.notExists(path)
                        ? new Window(new Policy(0, 0), 0, 0)
                        : JSON.readValue(Files.readAllBytes(path), Window.class);
                var next = change.apply(state);
                if (next != state) {
                    var temp = Files.createTempFile(journal, "rate-limit-", ".tmp");
                    try {
                        Files.write(temp, JSON.writeValueAsBytes(next));
                        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                }
                return next;
            } catch (IOException error) {
                throw new McpFailure("MCP_POLICY_UNAVAILABLE");
            }
        }
    }

    public static Policy readSnapshot(byte[] bytes) throws IOException {
        return JSON.readValue(bytes, Window.class).policy();
    }
}
