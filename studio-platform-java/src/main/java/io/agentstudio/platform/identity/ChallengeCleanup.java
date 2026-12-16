package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.persistence.Jdbc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/** Demand-driven, bounded cleanup. Idle workbenches do no database polling. */
final class ChallengeCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(ChallengeCleanup.class);
    private static final long INTERVAL_MS = 60_000;
    private final Jdbc db;
    private final Executor worker;
    private final AtomicLong next;

    ChallengeCleanup(Jdbc db, Executor worker, long now) {
        this.db = db;
        this.worker = worker;
        next = new AtomicLong(now + INTERVAL_MS);
    }

    void onIssued(long now) {
        long due = next.get();
        if (now < due || !next.compareAndSet(due, now + INTERVAL_MS)) return;
        try {
            worker.execute(() -> {
                try {
                    removeExpired(now);
                } catch (Exception failure) {
                    LOG.warn("captcha_cleanup failure={}", failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException busy) {
            // The executor reports saturation. An issued challenge must stay usable.
        }
    }

    private void removeExpired(long cutoff) throws Exception {
        db.read(c -> {
            var expired = rows(c, "SELECT id FROM studio_auth_challenge WHERE expires_at<?"
                    + " ORDER BY expires_at,id LIMIT 128", cutoff);
            if (expired.isEmpty()) return 0;
            Object[] args = new Object[expired.size() + 1];
            args[0] = cutoff;
            for (int i = 0; i < expired.size(); i++) args[i + 1] = expired.get(i).get("id");
            String placeholders = String.join(",", Collections.nCopies(expired.size(), "?"));
            return update(c, "DELETE FROM studio_auth_challenge WHERE expires_at<? AND id IN ("
                    + placeholders + ")", args);
        });
    }
}
