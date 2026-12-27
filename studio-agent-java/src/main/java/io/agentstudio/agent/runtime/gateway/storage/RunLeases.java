package io.agentstudio.agent.runtime.gateway.storage;

import io.agentstudio.agent.runtime.support.RuntimeDefaults;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Database time is authoritative. A lease only fences a single immutable run, never replays it. */
public record RunLeases(int seconds, int heartbeatSeconds, int scanSeconds, int threads) {
    public RunLeases {
        if (seconds < 10 || seconds > 3600) throw new IllegalArgumentException("Invalid STUDIO_RUNTIME_LEASE_SECONDS");
        if (heartbeatSeconds < 1 || heartbeatSeconds >= seconds)
            throw new IllegalArgumentException("Invalid STUDIO_RUNTIME_LEASE_HEARTBEAT_SECONDS");
        if (scanSeconds < 1 || scanSeconds > 3600)
            throw new IllegalArgumentException("Invalid STUDIO_RUNTIME_LEASE_SCAN_SECONDS");
        if (threads < 2 || threads > 32) throw new IllegalArgumentException("Invalid STUDIO_RUNTIME_LEASE_THREADS");
    }

    public static RunLeases from(Map<String, String> env) {
        return new RunLeases(number(env, "SECONDS"), number(env, "HEARTBEAT_SECONDS"),
                number(env, "SCAN_SECONDS"), number(env, "THREADS"));
    }

    private static int number(Map<String, String> env, String suffix) {
        String key = "STUDIO_RUNTIME_LEASE_" + suffix;
        String raw = env.get(key);
        if (raw == null) raw = RuntimeDefaults.value(key, null);
        if (raw == null || !raw.matches("[0-9]{1,4}")) throw new IllegalArgumentException("Invalid " + key);
        return Integer.parseInt(raw);
    }

    @Override public String toString() { return "RunLeases[configured]"; }

    record Lost(String session, String run) {}

    boolean renew(RuntimeMappers.RunMapper runs, String session, String run) {
        // A same-millisecond heartbeat can report zero changed rows. Check that the run
        // is still active and unexpired before treating a no-op as a successful renewal.
        return runs.heartbeat(session, run, seconds) == 1 || runs.heartbeatLive(session, run, seconds) == 1;
    }

    List<Lost> expired(Connection c) throws SQLException {
        var result = new ArrayList<Lost>();
        try (var q = c.prepareStatement("SELECT s.session_id,r.run_id FROM runtime_run r JOIN runtime_session s"
                + " ON s.id=r.session_key AND s.active_run_id=r.run_id WHERE r.terminal_type IS NULL"
                + " AND s.is_closed=0 AND r.update_time<=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(3))"
                + " ORDER BY r.update_time,r.id LIMIT 64")) {
            q.setInt(1, -seconds);
            try (var rows = q.executeQuery()) {
                while (rows.next()) result.add(new Lost(rows.getString(1), rows.getString(2)));
            }
        }
        return result;
    }
}
