package io.agentstudio.eval.config;

import io.agentstudio.eval.security.EndpointGuard;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.ConfigurableEnvironment;

/** Non-secret operational settings. Defaults live in application.yaml, safety bounds live here. */
public record EvalSettings(
        String bind, Integer port, Integer maxRequestBytes, Boolean emitTelemetry,
        Http http, Database db, Clients clients) {

    static EvalSettings load(ConfigurableEnvironment environment) {
        try {
            return Binder.get(environment).bind("studio.eval", EvalSettings.class)
                    .orElseThrow(() -> new IllegalArgumentException("Missing studio.eval configuration"));
        } catch (BindException invalid) {
            // A conversion error can contain the raw value that failed to bind.
            throw new IllegalArgumentException("Invalid evaluation configuration at " + invalid.getName());
        }
    }

    public EvalSettings {
        if (bind == null || !bind.matches("[a-zA-Z0-9_.:\\[\\]-]{1,253}")) {
            throw new IllegalArgumentException("Invalid evaluation bind address");
        }
        range("port", port, 0, 65535);
        range("max-request-bytes", maxRequestBytes, 4096, 16 * 1024 * 1024);
        if (emitTelemetry == null || http == null || db == null || clients == null) {
            throw new IllegalArgumentException("Incomplete evaluation configuration");
        }
    }

    public record Http(Integer backlog, Integer threads, Integer queueCapacity,
            Integer stopSeconds, Integer shutdownSeconds) {
        public Http {
            range("http.backlog", backlog, 1, 65535);
            range("http.threads", threads, 1, 256);
            range("http.queue-capacity", queueCapacity, 1, 65535);
            range("http.stop-seconds", stopSeconds, 0, 300);
            range("http.shutdown-seconds", shutdownSeconds, 1, 300);
        }
    }

    public record Database(Boolean autoInit, Integer poolSize, Integer minIdle,
            Integer connectionTimeoutMs, Integer validationTimeoutMs, Integer idleTimeoutMs,
            Integer maxLifetimeMs, Integer initializationFailTimeoutMs,
            Integer statementTimeoutSeconds, Integer maxPageSize,
            Integer insertBatch, Integer readBatch, Integer migrationBatch) {
        public Database {
            if (!Boolean.FALSE.equals(autoInit)) {
                throw new IllegalArgumentException("Automatic evaluation schema initialization is disabled");
            }
            range("db.pool-size", poolSize, 1, 64);
            range("db.min-idle", minIdle, 0, poolSize);
            range("db.connection-timeout-ms", connectionTimeoutMs, 250, 300_000);
            range("db.validation-timeout-ms", validationTimeoutMs, 250, 60_000);
            // HikariCP otherwise silently replaces too-short idle timeouts with its own defaults.
            range("db.idle-timeout-ms", idleTimeoutMs, 10_000, 1_799_000);
            range("db.max-lifetime-ms", maxLifetimeMs, 30_000, 3_600_000);
            range("db.initialization-fail-timeout-ms", initializationFailTimeoutMs, -1, 300_000);
            range("db.statement-timeout-seconds", statementTimeoutSeconds, 1, 3600);
            range("db.max-page-size", maxPageSize, 1, 500);
            range("db.insert-batch", insertBatch, 1, 1024);
            range("db.read-batch", readBatch, 1, 500);
            range("db.migration-batch", migrationBatch, 1, 500);
        }
    }

    public record Clients(String platformUrl, String observabilityUrl,
            Integer observabilityConnectTimeoutMs, Integer telemetryTimeoutMs, Integer traceTimeoutMs,
            Integer traceMaxBytes, Integer modelConnectTimeoutMs, Integer runnerTimeoutMs,
            Integer judgeTimeoutMs, String runnerModel, String judgeModel, String rubricPrompt) {
        public Clients {
            if (!EndpointGuard.isValidEndpoint(platformUrl, true)
                    || !EndpointGuard.isValidEndpoint(observabilityUrl, true)) {
                throw new IllegalArgumentException("Evaluation endpoints require HTTPS or loopback HTTP");
            }
            if (runnerModel == null || runnerModel.isBlank() || judgeModel == null || judgeModel.isBlank()) {
                throw new IllegalArgumentException("Missing evaluation model name");
            }
            if (rubricPrompt == null || rubricPrompt.isBlank() || rubricPrompt.length() > 32_000) {
                throw new IllegalArgumentException("Invalid evaluation rubric prompt");
            }
            range("clients.observability-connect-timeout-ms", observabilityConnectTimeoutMs, 1, 300_000);
            range("clients.telemetry-timeout-ms", telemetryTimeoutMs, 1, 300_000);
            range("clients.trace-timeout-ms", traceTimeoutMs, 1, 300_000);
            range("clients.trace-max-bytes", traceMaxBytes, 4096, 8 * 1024 * 1024);
            range("clients.model-connect-timeout-ms", modelConnectTimeoutMs, 1, 300_000);
            range("clients.runner-timeout-ms", runnerTimeoutMs, 1, 600_000);
            range("clients.judge-timeout-ms", judgeTimeoutMs, 1, 600_000);
        }
    }

    private static void range(String field, Integer value, int min, int max) {
        if (value == null || value < min || value > max) {
            throw new IllegalArgumentException("studio.eval." + field + " out of allowed bounds");
        }
    }
}
