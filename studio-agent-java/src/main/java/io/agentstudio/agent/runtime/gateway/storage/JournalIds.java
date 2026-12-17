package io.agentstudio.agent.runtime.gateway.storage;

/** Same epoch and 41/10/12 layout as the Pi store. Worker IDs must be unique across active writers. */
final class JournalIds {
    private final int worker;
    private long last = -1;
    private int counter;

    JournalIds(int worker) {
        if (worker < 1 || worker > 1023) throw new IllegalStateException("RUNTIME_WORKER_ID_INVALID");
        this.worker = worker;
    }

    synchronized long next() {
        long millis = System.currentTimeMillis() - 1704067200000L;
        if (millis < 0 || millis < last || millis >= (1L << 41))
            throw new IllegalStateException("RUNTIME_CLOCK_INVALID");
        if (millis != last) {
            counter = 0;
            last = millis;
        }
        if (counter >= 4096) throw new IllegalStateException("RUNTIME_ID_CAPACITY");
        return (millis << 22) | ((long) worker << 12) | counter++;
    }
}
