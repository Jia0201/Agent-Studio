package io.agentstudio.platform.channels;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.agentstudio.platform.config.ExternalStreamSettings;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.TimeMeter;
import io.github.bucket4j.TokensInheritanceStrategy;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** MySQL owns the policy. Only authenticated keys get a live Bucket4j budget on this gateway. */
final class AgentKeyRateLimit {
    private final Cache<String, Budget> active;
    private final TimeMeter clock;
    private final Semaphore capacity;

    AgentKeyRateLimit(LongSupplier millis) {
        this(millis, ExternalStreamSettings.defaults());
    }

    AgentKeyRateLimit(LongSupplier millis, ExternalStreamSettings settings) {
        clock = new TimeMeter() {
            @Override public long currentTimeNanos() { return TimeUnit.MILLISECONDS.toNanos(millis.getAsLong()); }
            @Override public boolean isWallClockBased() { return true; }
        };
        // Never evict a live key to make room for a new one: that would reset its budget.
        capacity = new Semaphore(settings.activeKeys());
        active = Caffeine.newBuilder().maximumSize(settings.activeKeys())
                .ticker(clock::currentTimeNanos).expireAfterAccess(Duration.ofSeconds(settings.idleSeconds()))
                .evictionListener((key, budget, cause) -> capacity.release()).build();
    }

    boolean admit(String keyId, int limit) {
        if (capacity.availablePermits() == 0) active.cleanUp();
        var budget = active.get(keyId, ignored -> {
            if (!capacity.tryAcquire()) return null;
            try {
                return new Budget(limit);
            } catch (RuntimeException failure) {
                capacity.release();
                throw failure;
            }
        });
        return budget != null && budget.consume(limit);
    }

    private Bandwidth bandwidth(int limit) {
        long next = TimeUnit.NANOSECONDS.toSeconds(clock.currentTimeNanos()) + 1;
        return Bandwidth.builder().capacity(limit)
                .refillIntervallyAligned(limit, Duration.ofSeconds(1), Instant.ofEpochSecond(next)).build();
    }

    private final class Budget {
        private final Bucket bucket;
        private int ceiling;

        Budget(int limit) {
            ceiling = limit;
            bucket = Bucket.builder().withCustomTimePrecision(clock).addLimit(bandwidth(limit)).build();
        }

        synchronized boolean consume(int limit) {
            if (limit > ceiling) {
                bucket.replaceConfiguration(BucketConfiguration.builder().addLimit(bandwidth(limit)).build(),
                        TokensInheritanceStrategy.ADDITIVE);
                ceiling = limit;
            }
            // Retain the spent tokens even on a decrease followed by an increase in the same second.
            if (limit < ceiling && bucket.getAvailableTokens() <= ceiling - limit) return false;
            return bucket.tryConsume(1);
        }
    }
}
