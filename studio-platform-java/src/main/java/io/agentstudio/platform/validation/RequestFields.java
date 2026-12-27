package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.Jdbc;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Shared identifiers and revision formats from the existing workbench contracts. */
public final class RequestFields {
    private RequestFields() {}

    public static String uuid(String id) {
        try {
            return UUID.fromString(id).toString();
        } catch (IllegalArgumentException e) {
            throw fail(400, "INVALID_IDENTIFIER");
        }
    }

    /** Only H5 session references accept execution IDs. File and run IDs remain UUIDs. */
    public static String experienceSession(String id) {
        if (SessionMode.EXECUTION.scopedId(id)) return id;
        if (id == null || id.length() != 36 || !id.equals(uuid(id))) throw fail(400, "INVALID_IDENTIFIER");
        return id;
    }

    public static String versionId(Jdbc.AuditActor a, String key, JsonNode body) {
        return UUID.nameUUIDFromBytes(
                        (a.tenantId()
                                        + "/"
                                        + a.spaceId()
                                        + "/"
                                        + a.userId()
                                        + "/"
                                        + key
                                        + "/"
                                        + body.toString())
                                .getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    public static String requestKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        return key;
    }

    public static long revision(String value) {
        try {
            long result = Long.parseLong(value);
            if (result < 1) throw new NumberFormatException();
            return result;
        } catch (Exception e) {
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        }
    }

    public static long expectedRevision(JsonNode input) {
        try {
            String value = input.path("expectedRevision").asText();
            if (!input.path("expectedRevision").isTextual() || !value.matches("[1-9][0-9]{0,18}"))
                throw new IllegalArgumentException();
            return Long.parseLong(value);
        } catch (Exception invalid) {
            throw fail(400, "INVALID_EXPECTED_REVISION");
        }
    }
}
