package io.agentstudio.platform;

/** 旧部署仅在解析和编译时将超时收敛到最多 600 秒，不改写原记录。 */
final class ModelRequestTimeout {
    static long compatible(long requested) {
        if (requested < 1000)
            throw new ConfigurationStore.Failure(422, "INVALID_MODEL_REQUEST_TIMEOUT");
        return Math.min(requested, 600000);
    }
}
