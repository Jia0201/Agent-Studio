package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import io.agentstudio.agent.runtime.gateway.storage.DirectMysqlSocketFactory;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeOrm;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** MySQL owns session order and recovery. Redis caches sealed state and wakes cursor readers. */
final class GatewayPersistence implements RuntimeEventSink, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayPersistence.class);
    final RuntimeJournal journal;
    private final HikariDataSource pool;
    private final RedisWakeups redis;
    private final Set<Reader> active = ConcurrentHashMap.newKeySet();
    private final ExecutorService readers = new ThreadPoolExecutor(0, 32, 15, TimeUnit.SECONDS,
            new SynchronousQueue<>(), job -> {
                var t = new Thread(job, "studio-session-cursor");
                t.setDaemon(true);
                return t;
            });

    GatewayPersistence(RuntimeJournal journal, HikariDataSource pool, RedisWakeups redis) {
        this.journal = journal;
        this.pool = pool;
        this.redis = redis;
        if (redis != null) redis.start(this::wake);
    }

    static boolean acceptsDatabase(String jdbc, String profile) {
        if (jdbc.matches("jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_runtime_[a-z0-9_]{1,48}[?]sslMode=VERIFY_IDENTITY"))
            return true;
        if (jdbc.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]{1,5}/studio_runtime_[a-z0-9_]{1,48}[?]sslMode=REQUIRED"))
            return true;
        // The shared MySQL test instance provides encryption but has no matching IP SAN.
        return "test".equals(profile) && jdbc.matches(
                "jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_runtime_test[?]sslMode=REQUIRED");
    }

    static GatewayPersistence open(Map<String,String> env) {
        return open(GatewayConfiguration.load(env));
    }

    static GatewayPersistence open(GatewayConfiguration settings) {
        var env = settings.environment;
        var hc = settings.pool();
        var cfg = config(env.get("STUDIO_RUNTIME_STORAGE_FILE"),
                Set.of("jdbcUrl", "username", "password", "keyBase64", "workerId"));
        String jdbc = required(cfg,"jdbcUrl");
        String user = required(cfg,"username");
        if (!acceptsDatabase(jdbc, env.get("STUDIO_ENV")) || "root".equalsIgnoreCase(user) || !cfg.path("workerId").isInt())
            throw new IllegalArgumentException("Dedicated runtime MySQL configuration required");
        byte[] key = key(cfg);
        HikariDataSource pool = null;
        try {
            hc.setJdbcUrl(jdbc);
            hc.setUsername(user);
            hc.setPassword(required(cfg, "password"));
            hc.addDataSourceProperty("socketFactory", DirectMysqlSocketFactory.class.getName());
            pool = new HikariDataSource(hc);
            try (var c = pool.getConnection(); var stmt = c.createStatement()) {
                if (c.getMetaData().getDatabaseMajorVersion() != 8) throw new IllegalStateException();
                stmt.executeQuery("SELECT id,session_id,chat_id,owner_hash,binding_cipher,checkpoint_cipher,"
                        + "checkpoint_seq,last_seq,active_run_id,is_closed FROM runtime_session LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,run_id,terminal_type,terminal_seq FROM runtime_run LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,event_seq,event_id,run_id,event_type,event_cipher FROM runtime_event LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,event_seq,message_type FROM runtime_message LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,checkpoint_seq,checkpoint_cipher FROM runtime_checkpoint LIMIT 0").close();
            }
            var shared = new RedisWakeups(env.get("STUDIO_RUNTIME_REDIS_FILE"), env.get("STUDIO_ENV"),
                    settings.redisInitialBackoffMs(), settings.redisMaxBackoffMs());
            try {
                var orm = new RuntimeOrm(pool, settings.statementTimeoutSeconds());
                var journal = new RuntimeJournal(orm, key, cfg.get("workerId").intValue(), shared);
                return new GatewayPersistence(journal, pool, shared);
            } catch (RuntimeException failed) {
                shared.close();
                throw failed;
            }
        } catch (Exception failure) {
            if (pool != null) pool.close();
            throw new IllegalStateException("RUNTIME_STORAGE_CONFIGURATION_UNAVAILABLE");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    static JsonNode config(String file, Set<String> fields) {
        try {
            var path = Path.of(file);
            var attr = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || !attr.owner().getName().equals(System.getProperty("user.name"))
                    || !attr.permissions().equals(PosixFilePermissions.fromString("rw-------")))
                throw new IllegalArgumentException();
            try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                var data = stream.readNBytes(16385);
                try {
                    if (data.length > 16384) throw new IllegalArgumentException();
                    var node = SessionNode.JSON.readTree(data);
                    if (!node.isObject()) throw new IllegalArgumentException();
                    node.fieldNames().forEachRemaining(k -> {
                        if (!fields.contains(k)) throw new IllegalArgumentException();
                    });
                    return node;
                } finally {
                    Arrays.fill(data, (byte) 0);
                }
            }
        } catch (Exception rejected) {
            throw new IllegalArgumentException("Private runtime storage configuration required");
        }
    }

    static String required(JsonNode node, String key) {
        var v = node.path(key).textValue();
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Missing storage setting");
        return v;
    }

    static byte[] key(JsonNode cfg) {
        var key = Base64.getDecoder().decode(required(cfg, "keyBase64"));
        if (key.length != 32) throw new IllegalArgumentException("Invalid storage key");
        return key;
    }

    public RuntimeEvent emit(String session, String type, String run, String reply, String source, JsonNode payload) {
        return committed(journal.emit(session, type, run, reply, source, payload), session);
    }

    void startCompaction(String session, String owner, String run, RuntimeKind runtime,
            String reply, JsonNode evidence) {
        committed(journal.startCompaction(session, owner, run, runtime, reply, evidence), session);
    }

    RuntimeJournal.Admission admit(String session, String owner, String run, JsonNode input, JsonNode started,
            long cachedSequence, String expectedAgentId) {
        var admission = journal.admit(session, owner, run, input, started, cachedSequence, expectedAgentId);
        committed(admission.input(), session);
        return admission;
    }

    long complete(String session, String run, String reply, JsonNode answer, String outcomeType,
            JsonNode outcome, String terminalType, JsonNode terminal, byte[] checkpoint) {
        return committed(journal.complete(session, run, reply, answer, outcomeType, outcome,
                terminalType, terminal, checkpoint), session).seq();
    }

    boolean notificationsReady() { return redis != null && redis.ready(); }

    private RuntimeEvent committed(RuntimeEvent event, String session) {
        var topic = topic(session);
        wake(topic);
        if (redis != null) redis.publish(topic);
        return event;
    }

    private String topic(String session) { return redis == null ? session : redis.topic(session); }
    private void wake(String topic) {
        for (Reader reader : active) if (topic.equals(reader.topic)) reader.signal.offer(true);
    }

    @Override public List<RuntimeEvent> list(String id, long after, int limit) {
        return journal.list(id, after, limit);
    }

    @Override public List<RuntimeEvent> sessionTranscript(String id, long after) {
        return journal.transcript(id, after, 1000);
    }

    @Override public AutoCloseable subscribe(String session, long after, Consumer<RuntimeEvent> listener) {
        var reader = new Reader(session, after, listener);
        active.add(reader);
        try {
            readers.execute(reader);
            return reader;
        } catch (RejectedExecutionException full) {
            reader.close();
            throw new IsolatedRuntimeEngine.Unavailable("RUNTIME_STREAM_CAPACITY");
        }
    }

    interface Cursor extends AutoCloseable {
        boolean closed();
    }

    private final class Reader implements Runnable, Cursor {
        public boolean closed() { return stopped.get(); }
        final String session, topic;
        final ArrayBlockingQueue<Boolean> signal = new ArrayBlockingQueue<>(1);
        final AtomicBoolean stopped = new AtomicBoolean();
        final Consumer<RuntimeEvent> listener;
        long after;

        Reader(String session, long after, Consumer<RuntimeEvent> listener) {
            this.session = session;
            this.topic = topic(session);
            this.after = after;
            this.listener = listener;
        }

        public void run() {
            try {
                while (!stopped.get()) {
                    var page = list(session, after, 16);
                    if (page.isEmpty()) {
                        // Cover a dropped notification or disconnected subscriber. No idle global scan.
                        signal.poll(5, TimeUnit.SECONDS);
                        continue;
                    }
                    for (var event : page) {
                        if (stopped.get()) return;
                        listener.accept(event);
                        after = event.seq();
                    }
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failed) {
                LOG.warn("runtime_event_stream_interrupted type={}", failed.getClass().getSimpleName());
            } finally { close(); }
        }

        public void close() {
            stopped.set(true);
            active.remove(this);
            signal.offer(true);
        }
    }

    @Override public void close() {
        active.forEach(Reader::close);
        readers.shutdownNow();
        if (redis != null) redis.close();
        journal.close();
        if (pool != null) pool.close();
    }
}
