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
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** MySQL owns session order and recovery. Redis wakes cursor readers. */
final class GatewayPersistence implements RuntimeEventSink, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayPersistence.class);
    final RuntimeJournal journal;
    private final HikariDataSource pool;
    private final RedisWakeups redis;
    private final ConcurrentMap<String, Set<Reader>> active = new ConcurrentHashMap<>();
    private final ExecutorService readers;
    private final ScheduledThreadPoolExecutor leases;

    GatewayPersistence(RuntimeJournal journal, HikariDataSource pool, RedisWakeups redis) {
        int size = pool == null ? 1 : pool.getMaximumPoolSize();
        readers = new ThreadPoolExecutor(size, size, 15, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(GatewayPolicy.HTTP_BACKLOG * size), job -> {
                    var t = new Thread(job, "studio-session-cursor");
                    t.setDaemon(true);
                    return t;
                });
        this.journal = journal;
        this.pool = pool;
        this.redis = redis;
        if (redis != null) redis.start(this::wake);
        var policy = journal.leasePolicy();
        leases = new ScheduledThreadPoolExecutor(policy.threads(), job -> {
            var t = new Thread(job, "studio-run-lease");
            t.setDaemon(true);
            return t;
        });
        leases.setRemoveOnCancelPolicy(true);
        leases.scheduleWithFixedDelay(() -> {
            try { journal.recoverExpired((session, event) -> committed(event, session)); }
            catch (RuntimeException unavailable) { LOG.warn("RUNTIME_LEASE_RECOVERY_UNAVAILABLE"); }
        }, 0, policy.scanSeconds(), TimeUnit.SECONDS);
    }

    ScheduledFuture<?> heartbeat(String session, String run, BooleanSupplier activeRun, Runnable lost) {
        int interval = journal.leasePolicy().heartbeatSeconds();
        return leases.scheduleWithFixedDelay(() -> {
            if (!activeRun.getAsBoolean()) return;
            try {
                if (journal.renew(session, run)) return;
            } catch (RuntimeException unavailable) {
                LOG.warn("RUNTIME_LEASE_RENEWAL_UNCONFIRMED");
            }
            lost.run();
        }, interval, interval, TimeUnit.SECONDS);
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
        var leasePolicy = settings.runLeases();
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
                stmt.executeQuery("SELECT id,session_id,chat_id,owner_hash,binding_cipher,"
                        + "checkpoint_seq,last_seq,active_run_id,is_closed FROM runtime_session LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,run_id,terminal_type,terminal_seq,update_time FROM runtime_run LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,event_seq,event_id,run_id,event_type,event_cipher FROM runtime_event LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,event_seq,message_type FROM runtime_message LIMIT 0").close();
                stmt.executeQuery("SELECT id,session_key,checkpoint_seq,checkpoint_cipher FROM runtime_checkpoint LIMIT 0").close();
            }
            var shared = new RedisWakeups(env.get("STUDIO_RUNTIME_REDIS_FILE"), env.get("STUDIO_ENV"),
                    settings.redisInitialBackoffMs(), settings.redisMaxBackoffMs());
            try {
                var orm = new RuntimeOrm(pool, settings.statementTimeoutSeconds(), "test".equals(env.get("STUDIO_ENV")));
                // Admission already returns the authoritative checkpoint with the session fence.
                // Redis only wakes other readers. No extra network lookup before each turn.
                var bindings = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                        .maximumSize(settings.bindingCacheSize())
                        .expireAfterWrite(java.time.Duration.ofSeconds(settings.bindingCacheSeconds()));
                var journal = new RuntimeJournal(orm, key, cfg.get("workerId").intValue(), null, bindings, leasePolicy);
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
        var event = journal.emit(session, type, run, reply, source, payload);
        var topic = topic(session);
        var group = active.get(topic);
        if (group != null) group.forEach(reader -> reader.acceptCommitted(event));
        if (redis != null) redis.publish(topic);
        return event;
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
        if (topic.isEmpty()) active.values().forEach(group -> group.forEach(Reader::signal));
        else {
            var group = active.get(topic);
            if (group != null) group.forEach(Reader::signal);
        }
    }

    @Override public List<RuntimeEvent> list(String id, long after, int limit) {
        return journal.list(id, after, limit);
    }

    @Override public List<RuntimeEvent> sessionTranscript(String id, long after) {
        return journal.transcript(id, after, 1000);
    }

    @Override public AutoCloseable subscribe(String session, long after, Consumer<RuntimeEvent> listener) {
        var reader = new Reader(session, after, listener);
        active.compute(reader.topic, (key, existing) -> {
            Set<Reader> group = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            group.add(reader);
            return group;
        });
        reader.signal();
        if (reader.closed()) throw new IsolatedRuntimeEngine.Unavailable("RUNTIME_STREAM_CAPACITY");
        return reader;
    }

    interface Cursor extends AutoCloseable {
        boolean closed();
        CompletionStage<Void> completion();
    }

    // A quiet subscription owns neither a worker nor a database connection. Register before
    // replay, and retain a wakeup arriving between the final SELECT and worker release.
    private final class Reader implements Runnable, Cursor {
        final String session, topic;
        final CompletableFuture<Void> stopped = new CompletableFuture<>();
        final AtomicBoolean scheduled = new AtomicBoolean();
        final AtomicBoolean dirty = new AtomicBoolean();
        final Consumer<RuntimeEvent> listener;
        long after;

        Reader(String session, long after, Consumer<RuntimeEvent> listener) {
            this.session = session;
            this.topic = topic(session);
            this.after = after;
            this.listener = listener;
        }

        public boolean closed() { return stopped.isDone(); }
        public CompletionStage<Void> completion() { return stopped; }

        // Only a single committed event can bypass replay. Private events always pass
        // through the journal projection. On contention a single wake covers the burst.
        void acceptCommitted(RuntimeEvent event) {
            if (closed()) return;
            if (event.payload().has("debugDetails") || !scheduled.compareAndSet(false, true)) {
                signal();
                return;
            }
            try {
                readers.execute(() -> {
                    try {
                        if (closed() || event.seq() <= after) return;
                        if (event.seq() != after + 1) {
                            dirty.set(true);
                            return;
                        }
                        listener.accept(event);
                        after = event.seq();
                    } catch (RuntimeException failed) {
                        fail("direct", failed);
                    } finally {
                        release();
                    }
                });
            } catch (RejectedExecutionException full) { fail("direct_queue", full); }
        }

        private void release() {
            scheduled.set(false);
            if (dirty.get()) signal();
        }

        void signal() {
            dirty.set(true);
            if (!closed() && scheduled.compareAndSet(false, true)) {
                try { readers.execute(this); }
                catch (RejectedExecutionException full) { fail("replay_queue", full); }
            }
        }

        @Override public void run() {
            try {
                if (closed()) return;
                dirty.set(false);
                var page = journal.page(session, after, 64, false);
                for (var event : page.events()) {
                    if (closed()) return;
                    listener.accept(event);
                    after = event.seq();
                }
                if (page.more()) dirty.set(true);
            } catch (RuntimeException failed) {
                fail("replay", failed);
            } finally {
                release();
            }
        }

        private void fail(String stage, RuntimeException cause) {
            String code = cause instanceof RejectedExecutionException
                    ? "RUNTIME_STREAM_CAPACITY" : "RUNTIME_STREAM_INTERRUPTED";
            if (!stopped.completeExceptionally(new IllegalStateException(code, cause))) return;
            LOG.warn("runtime_event_stream_interrupted stage={} code={}", stage, code);
            detach();
        }

        public void close() {
            if (stopped.complete(null)) detach();
        }

        private void detach() {
            active.computeIfPresent(topic, (key, group) -> {
                group.remove(this);
                return group.isEmpty() ? null : group;
            });
        }
    }

    @Override public void close() {
        active.values().forEach(group -> group.forEach(Reader::close));
        leases.shutdownNow();
        readers.shutdownNow();
        if (redis != null) redis.close();
        journal.close();
        if (pool != null) pool.close();
    }
}
