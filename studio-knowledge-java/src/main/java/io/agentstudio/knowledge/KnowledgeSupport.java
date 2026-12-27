package io.agentstudio.knowledge;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class KnowledgeSupport {
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private KnowledgeSupport() {}

    public static final class Failure extends RuntimeException {
        public final int status;

        private Failure(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    public static Failure fail(int status, String code) {
        return new Failure(status, code);
    }
}
