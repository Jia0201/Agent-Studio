package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.runtime.support.RuntimeDefaults;
import java.util.Map;

/** Non-secret execution settings, frozen once per gateway. Timeouts are ceilings, never extra turn time. */
record TurnLimits(int warmSlots, int previewThreads, int turnThreads, int workerIdleSeconds,
        int shutdownSeconds, int sessionIdleMinutes, int sessionScanSeconds,
        int turnTimeoutMs, int admissionTimeoutMs, int catalogTtlSeconds, int prepareThreads,
        int prepareTimeoutMs, int connectMs, int customToolMs, int fileMs, int scriptMs, int pythonMs,
        int approvalMs, int stepMs, int cleanupMs, int readyMs, int mailboxMs) {

    static TurnLimits from(Map<String, String> env) {
        return new TurnLimits(
                setting(env, "WARM_SLOTS", 1, 512),
                setting(env, "PREVIEW_THREADS", 1, 32),
                setting(env, "TURN_THREADS", 1, 128),
                setting(env, "WORKER_IDLE_SECONDS", 1, 3600),
                setting(env, "SHUTDOWN_SECONDS", 1, 120),
                setting(env, "SESSION_IDLE_MINUTES", 1, 1440),
                setting(env, "SESSION_SCAN_SECONDS", 1, 3600),
                setting(env, "TURN_TIMEOUT_MS", 1000, 600_000),
                setting(env, "ADMISSION_TIMEOUT_MS", 1, 60_000),
                setting(env, "CATALOG_TTL_SECONDS", 1, 3600),
                setting(env, "PREPARE_THREADS", 1, 32),
                setting(env, "PREPARE_TIMEOUT_MS", 1, 60_000),
                setting(env, "TOOL_CONNECT_MS", 1, 60_000),
                setting(env, "CUSTOM_TOOL_TIMEOUT_MS", 1, 600_000),
                setting(env, "FILE_TIMEOUT_MS", 1, 600_000),
                setting(env, "SKILL_SCRIPT_TIMEOUT_MS", 1, 600_000),
                setting(env, "PYTHON_TIMEOUT_MS", 1, 600_000),
                setting(env, "APPROVAL_TIMEOUT_MS", 1, 180_000),
                setting(env, "STEP_TIMEOUT_MS", 1, 600_000),
                setting(env, "CLEANUP_TIMEOUT_MS", 1, 60_000),
                setting(env, "READY_TIMEOUT_MS", 1, 60_000),
                setting(env, "MAILBOX_TIMEOUT_MS", 1, 60_000));
    }

    private static int setting(Map<String, String> env, String suffix, int min, int max) {
        return RuntimeDefaults.number(env, "STUDIO_RUNTIME_" + suffix, min, max);
    }
}
