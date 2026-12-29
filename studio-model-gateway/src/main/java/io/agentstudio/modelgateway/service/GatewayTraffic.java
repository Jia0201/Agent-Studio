package io.agentstudio.modelgateway.service;

import io.agentstudio.contracts.model.ModelGateway;
import java.time.Clock;
import java.util.Objects;

/** A single, platform-wide admission point. No locks or database transactions span provider I/O. */
public final class GatewayTraffic implements ModelGateway {
    private final Store store;
    private final Clock clock;
    private Policy current;
    private long second;
    private long secondCalls;
    private long minute;
    private long minuteCalls;
    private int active;

    public GatewayTraffic(Store store, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.clock = clock;
    }

    private Policy policy() throws Exception {
        if (current == null) current = Objects.requireNonNull(store.load());
        return current;
    }

    private void rollWindow() {
        long now = clock.instant().getEpochSecond();
        if (second != now) {
            second = now;
            secondCalls = 0;
        }
        if (minute != now / 60) {
            minute = now / 60;
            minuteCalls = 0;
        }
    }

    public Snapshot settings(Commit commit) throws Exception {
        if (commit != null) {
            synchronized (this) {
                rollWindow();
                var saved = commit.save(active, minuteCalls);
                current = Objects.requireNonNull(saved.current());
                return saved.receipt();
            }
        }
        Policy p;
        int currentActive;
        long currentMinuteCalls;
        synchronized (this) {
            rollWindow();
            p = policy();
            currentActive = active;
            currentMinuteCalls = minuteCalls;
        }
        var totals = store.totals();
        return new Snapshot(p, new Metrics(totals.calls(), totals.failures(), totals.limited(),
                totals.tokens(), totals.reported(), currentActive, currentMinuteCalls));
    }

    public Policy admit() throws Exception {
        synchronized (this) {
            var p = policy();
            rollWindow();
            if (active < p.concurrency() && secondCalls < p.rps() && minuteCalls < p.rpm()) {
                active++;
                secondCalls++;
                minuteCalls++;
                return p;
            }
        }
        store.add(new Totals(0, 0, 1, 0, 0));
        return null;
    }

    public void finish(boolean failed, long tokens) throws Exception {
        synchronized (this) {
            active--;
        }
        store.add(new Totals(1, failed ? 1 : 0, 0, Math.max(0, tokens), tokens < 0 ? 0 : 1));
    }
}
