package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderActivity;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

final class BuiltinActivityRequest {
    static final String PREFIX = "builtin/activity/";
    private static final Set<String> ACTIONS =
            Set.of("start", "message", "edit", "approve", "reject", "mode", "save", "undo");

    private BuiltinActivityRequest() {}

    static JsonNode read(Accounts.Actor actor, Jdbc db, String session, String rawQuery) throws Exception {
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        var owner = actor.memberPrincipal();
        var id = RequestFields.uuid(session);
        var query = HttpApi.query(rawQuery);
        if (!query.keySet().equals(Set.of("action", "createdAt")) || !ACTIONS.contains(query.get("action"))) {
            throw fail(400, "INVALID_BUILDER_ACTIVITY");
        }
        var timestamp = query.get("createdAt");
        try {
            var time = Instant.parse(timestamp);
            if (!time.toString().equals(timestamp) || time.getNano() % 1_000_000 != 0) {
                throw fail(400, "INVALID_BUILDER_ACTIVITY");
            }
            return new BuilderActivity(db).read(owner, id, query.get("action"), time.toEpochMilli());
        } catch (DateTimeParseException | ArithmeticException e) {
            throw fail(400, "INVALID_BUILDER_ACTIVITY");
        }
    }
}
