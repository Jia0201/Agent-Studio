package io.agentstudio.observability.persistence;

import io.agentstudio.observability.config.ObservabilityProperties;
import org.springframework.stereotype.Component;

/**
 * 64-bit Snowflake ID generator matching the backend observation database specification
 * (EPOCH = 2024-01-01T00:00:00Z = 1704067200000ms, nodeId in [1, 1023]).
 */
@Component
public class SnowflakeIdGenerator {
    public static final long EPOCH_MS = 1704067200000L;

    private final long nodeId;
    private long lastTimestamp = -1L;
    private long sequence = 0L;

    public SnowflakeIdGenerator(ObservabilityProperties properties) {
        int configured = properties.getNodeId();
        if (configured < 1 || configured >= 1024) {
            throw new IllegalArgumentException("STUDIO_OBS_NODE_ID must be in [1, 1023]");
        }
        this.nodeId = configured;
    }

    public synchronized long nextId() {
        long now = System.currentTimeMillis() - EPOCH_MS;
        if (now < lastTimestamp || now < 0 || now >= (1L << 41)) {
            throw new IllegalStateException("Invalid Snowflake clock");
        }
        if (now == lastTimestamp && sequence >= 4096L) {
            for (int retry = 0; now == lastTimestamp && retry < 100; retry++) {
                try {
                    Thread.sleep(0, 200_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while generating Snowflake ID");
                }
                now = System.currentTimeMillis() - EPOCH_MS;
            }
            if (now <= lastTimestamp || now >= (1L << 41)) {
                throw new IllegalStateException("Snowflake clock stalled");
            }
        }
        if (now > lastTimestamp) {
            lastTimestamp = now;
            sequence = 0L;
        }
        long seq = sequence++;
        return (now << 22) | (nodeId << 12) | seq;
    }
}
