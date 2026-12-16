package io.agentstudio.platform.persistence;

import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/** 41-bit UTC milliseconds, 10-bit node and 12-bit sequence. Node 0 is for isolated tests only. */
public final class StudioIds {
    private static final long EPOCH = 1704067200000L;
    private static final StudioIds INSTANCE = new StudioIds(0, System::currentTimeMillis);
    private final LongSupplier clock;
    private int node;
    private long previous = -1;
    private int sequence;

    StudioIds(int node, LongSupplier clock) {
        this.node = node;
        this.clock = clock;
    }

    public static void configure(int node) {
        if (node < 1 || node > 1023)
            throw new IllegalArgumentException("STUDIO_SNOWFLAKE_NODE must be 1..1023");
        synchronized (INSTANCE) {
            // Zero is reserved for unconfigured, isolated fixtures. A configured node is immutable.
            if (INSTANCE.node != 0 && node != INSTANCE.node)
                throw new IllegalStateException("Cannot change active node");
            INSTANCE.node = node;
        }
    }

    public static long next() {
        return INSTANCE.issue();
    }

    synchronized long issue() {
        long ms = clock.getAsLong() - EPOCH;
        if (ms < previous || ms < 0 || ms >= (1L << 41))
            throw new IllegalStateException("Snowflake clock outside valid range");
        if (ms == previous && sequence == 4095) {
            for (int retry = 0; ms == previous && retry < 100; retry++) {
                LockSupport.parkNanos(100_000);
                ms = clock.getAsLong() - EPOCH;
            }
            if (ms <= previous || ms >= (1L << 41))
                throw new IllegalStateException("Snowflake clock stalled");
        }
        sequence = ms == previous ? sequence + 1 : 0;
        previous = ms;
        return (ms << 22) | ((long) node << 12) | sequence;
    }
}
