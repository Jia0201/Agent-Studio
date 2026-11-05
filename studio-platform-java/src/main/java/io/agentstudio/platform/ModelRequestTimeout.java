package io.agentstudio.platform;

/** Older deployments allow 600s; the Agent transport supports at most 300s. */
final class ModelRequestTimeout {
    static long compatible(long requested) {
        if (requested < 1000 || requested > 600000)
            throw new ConfigurationStore.Failure(422, "INVALID_MODEL_REQUEST_TIMEOUT");
        return Math.min(requested, 300000);
    }
}
