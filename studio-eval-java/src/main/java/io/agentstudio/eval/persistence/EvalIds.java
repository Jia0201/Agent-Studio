package io.agentstudio.eval.persistence;

import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/**
 * 64-bit Snowflake ID generator matching studio-platform-java's StudioIds layout
 * (41-bit UTC ms since 2024-01-01 + 10-bit node + 12-bit sequence).
 */
public final class EvalIds {
    private static final long EPOCH = 1704067200000L;
    private static final EvalIds INSTANCE = new EvalIds(0, System::currentTimeMillis);

    private final LongSupplier clock;
    private int node;
    private long previous = -1L;
    private int sequence;

    EvalIds(int node, LongSupplier clock) {
        this.node = node;
        this.clock = clock;
    }

    public static void configure(int node) {
        if (node < 0 || node > 1023) {
            throw new IllegalArgumentException("STUDIO_SNOWFLAKE_NODE must be 0..1023");
        }
        synchronized (INSTANCE) {
            INSTANCE.node = node;
        }
    }

    public static long next() {
        return INSTANCE.issue();
    }

    synchronized long issue() {
        long ms = clock.getAsLong() - EPOCH;
        if (ms < previous || ms < 0 || ms >= (1L << 41)) {
            throw new IllegalStateException("Snowflake clock outside valid range");
        }
        if (ms == previous && sequence == 4095) {
            for (int retry = 0; ms == previous && retry < 100; retry++) {
                LockSupport.parkNanos(100_000L);
                ms = clock.getAsLong() - EPOCH;
            }
            if (ms <= previous || ms >= (1L << 41)) {
                throw new IllegalStateException("Snowflake clock stalled");
            }
        }
        sequence = (ms == previous) ? sequence + 1 : 0;
        previous = ms;
        return (ms << 22) | ((long) node << 12) | sequence;
    }
}
