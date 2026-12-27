package io.agentstudio.contracts.model;

/** Management and accounting contract. Inference itself always uses the authenticated wire route. */
public interface ModelGateway {
    record Policy(long revision, int rpm, int concurrency, int timeoutSeconds, int rps) {
        public static final int MAX_RPS = 100;
        public static final int MAX_RPM = 1000;
        public static final int MAX_CONCURRENCY = 100;
        public static final int DEFAULT_CONCURRENCY = 50;

        /** Legacy callers had no seconds field and used a zero minute limit. Both now have hard ceilings. */
        public Policy(long revision, int rpm, int concurrency, int timeoutSeconds) {
            this(revision, rpm == 0 ? MAX_RPM : rpm, concurrency, timeoutSeconds, MAX_RPS);
        }

        public Policy {
            if (revision < 0 || revision > 9007199254740991L || rpm < 1 || rpm > MAX_RPM
                    || rps < 1 || rps > MAX_RPS || concurrency < 1 || concurrency > MAX_CONCURRENCY
                    || timeoutSeconds < 1 || timeoutSeconds > 600)
                throw new IllegalArgumentException("Invalid model gateway policy");
        }
    }

    record Totals(long calls, long failures, long limited, long tokens, long reported) {}
    record Metrics(long calls, long failures, long limited, long tokens, long reported,
                          int active, long minuteCalls) {}
    record Snapshot(Policy policy, Metrics metrics) {}
    /** A replayed receipt can be older than the policy currently in force. */
    record Saved(Policy current, Snapshot receipt) {}

    interface Store {
        Policy load() throws Exception;
        Totals totals() throws Exception;
        void add(Totals delta) throws Exception;
    }

    @FunctionalInterface
    interface Commit {
        Saved save(int active, long minuteCalls) throws Exception;
    }

    Snapshot settings(Commit commit) throws Exception;
    Policy admit() throws Exception;
    void finish(boolean failed, long tokens) throws Exception;
}
