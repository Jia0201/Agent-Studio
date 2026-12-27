package io.agentstudio.platform.persistence;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** Immutable bodies only. Membership, revocation, scoped version and strategy are checked on every use. */
public final class ExperienceContent {
    private static final int MAX_CHARS = 128 * 1024;
    private static final int MAX_ENTRIES = 64;
    private static final long TTL = TimeUnit.MINUTES.toNanos(5);

    private record Key(WorkspacePrincipal owner, String type, String id, String version, String digest) {}

    private static final class Entry {
        final String body;
        final long since = System.nanoTime();

        Entry(String body) {
            this.body = body;
        }
    }

    private final LinkedHashMap<Key, Entry> values = new LinkedHashMap<>(16, 0.75f, true);

    private synchronized String get(Key key) {
        var cached = values.get(key);
        if (cached == null) return null;
        if (System.nanoTime() - cached.since < TTL) return cached.body;
        values.remove(key);
        return null;
    }

    private synchronized void put(Key key, String body) {
        if (body.length() > MAX_CHARS) return;
        values.put(key, new Entry(body));
        if (values.size() > MAX_ENTRIES) values.remove(values.keySet().iterator().next());
    }

    private String read(Connection c, Key key, Object root) throws Exception {
        String body = get(key);
        if (body != null) return body;
        body = RelationalValues.read(c, root);
        if (body == null || !ConfigurationStore.hash(body).equals(key.digest()))
            throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        put(key, body);
        return body;
    }

    String definition(Connection c, WorkspacePrincipal owner, String agent, long revision,
            String digest, Object root) throws Exception {
        return read(c, new Key(owner, "agent", agent, Long.toString(revision), digest), root);
    }

    public String home(Connection c, WorkspacePrincipal owner, String home, String version,
            String digest, Object root) throws Exception {
        return read(c, new Key(owner, "home", home, version, digest), root);
    }
}
