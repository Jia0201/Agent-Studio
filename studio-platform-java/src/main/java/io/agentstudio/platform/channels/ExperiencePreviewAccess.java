package io.agentstudio.platform.channels;

import static io.agentstudio.platform.channels.ExperienceConsumers.*;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ExperiencePreviews;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The workbench opens the preview once. H5 receives no workbench session or management rights. */
final class ExperiencePreviewAccess {
    // Routing hint only. An older, fully random credential may have this prefix too.
    private static final String PREFIX = "e51a";
    private final ExperienceApplications experiences;
    private final Resources resources;

    ExperiencePreviewAccess(ExperienceApplications experiences) {
        this.experiences = experiences;
        this.resources = experiences.resources;
    }

    private static String token() {
        return PREFIX + Passwords.token().substring(PREFIX.length());
    }

    JsonNode open(Accounts.Actor actor, String id, JsonNode input, String key) throws Exception {
        RequestFields.uuid(id);
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (!experiences.previewReady.getAsBoolean()) throw fail(503, "EXPERIENCE_PREVIEW_NOT_READY");
        String origin = input.get("audienceOrigin").textValue();
        String retry = Passwords.digest(json(List.of("preview-access", actor.tenantId(),
                actor.spaceId(), actor.userId(), id, key)));
        String digest = Passwords.digest(json(List.of(origin, input.get("expectedRevision").textValue())));
        String aad = retry + ":" + actor.sessionHash() + ":" + digest;
        try {
            return resources.db.tx(c -> {
                var pin = ExperiencePreviews.preview(c, actor.principal(), actor.sessionHash(), id,
                        retry, System.currentTimeMillis(), Accounts.SESSION_IDLE_MS);
                if (!text(pin, "revision").equals(input.get("expectedRevision").textValue()))
                    throw fail(409, "EXPERIENCE_DRAFT_CHANGED");
                if (pin.get("prior_id") != null) return replay(c, actor, id, retry, digest);
                if (pin.get("home_version_id") == null) throw fail(409, "HOME_NOT_PUBLISHED");
                if (pin.get("fixed_version") == null || number(pin, "home_revision") != number(pin, "pinned_revision"))
                    throw fail(409, "HOME_PUBLICATION_MISMATCH");
                if (pin.get("fixed_agent") != null && !text(pin, "agent_id").equals(text(pin, "fixed_agent")))
                    throw fail(409, "HOME_APPLICATION_MISMATCH");
                if (pin.get("release_id") == null) throw fail(409, "AGENT_NOT_PUBLISHED");
                var publication = publication(c, actor, pin);
                String raw = token();
                long until = System.currentTimeMillis() + 900_000;
                var access = new ExperiencePreviews.Access(id, actor.sessionHash(), retry, digest,
                        origin, Passwords.digest(raw), resources.encrypt(raw, aad), until);
                ExperiencePreviews.insert(c, actor.principal(), access, pin);
                audit(c, actor, "experience.preview.opened", id);
                return response(raw, id, until, publication);
            });
        } catch (java.sql.SQLException conflict) {
            if (!"23505".equals(conflict.getSQLState()) && conflict.getErrorCode() != 1062) throw conflict;
            // A concurrent retry won the unique key. Read its committed access after rollback.
            return resources.db.read(c -> replay(c, actor, id, retry, digest));
        }
    }

    private JsonNode replay(Connection c, Accounts.Actor actor, String id, String retry, String digest)
            throws Exception {
        var row = ExperiencePreviews.retry(c, actor.principal(), id, retry,
                System.currentTimeMillis(), Accounts.SESSION_IDLE_MS);
        if (row == null || !equal(digest, text(row, "request_hash"))
                || !equal(actor.sessionHash(), text(row, "login_hash")))
            throw fail(409, "IDEMPOTENCY_CONFLICT");
        if (number(row, "revision") != number(row, "draft_revision"))
            throw fail(409, "EXPERIENCE_DRAFT_CHANGED");
        long until = number(row, "access_until");
        if (until <= System.currentTimeMillis() || yes(row, "is_revoked"))
            throw fail(409, "EXPERIENCE_PREVIEW_EXPIRED");
        String raw = resources.decrypt(text(row, "access_ciphertext"), retry + ":" + actor.sessionHash() + ":" + digest);
        return response(raw, id, until, publication(c, actor, row));
    }

    private static JsonNode response(String raw, String id, long until, ObjectNode publication) {
        return ExperienceApplications.object().put("accessToken", raw).put("experienceId", id)
                .put("expiresAt", Instant.ofEpochMilli(until).toString())
                .set("presentation", publication.get("presentation"));
    }

    private ObjectNode publication(Connection c, Accounts.Actor actor, Map<String, Object> row) throws Exception {
        row.put("home_json", experiences.configurations.previewContent().home(c, actor.principal(),
                text(row, "home_id"), text(row, "home_version_id"), text(row, "content_hash"), row.get("home_root")));
        return ExperiencePins.publication(row, "0", ExperiencePins.home(row));
    }

    Consumer authenticate(String raw, String origin) throws Exception {
        if (!raw.startsWith(PREFIX)) return null;
        return resources.db.read(c -> {
            var row = ExperiencePreviews.authorized(c, Passwords.digest(raw),
                    System.currentTimeMillis(), Accounts.SESSION_IDLE_MS);
            if (row == null) return null;
            if (origin != null && !origin.equals(text(row, "origin")))
                throw fail(403, "EXPERIENCE_AUDIENCE_DENIED");
            long until = number(row, "access_until");
            if (yes(row, "is_revoked") || until <= System.currentTimeMillis())
                throw fail(401, "EXPERIENCE_CREDENTIAL_EXPIRED");
            return consumer(c, row, until);
        });
    }

    private Consumer consumer(Connection c, Map<String, Object> row, long expires) throws Exception {
        String login = text(row, "login_hash");
        var actor = Accounts.actor(row, login);
        String id = text(row, "experience_id");
        var pin = publication(c, actor, row)
                .put("accessMode", "preview").put("draftRevision", text(row, "draft_revision"));
        return new Consumer(previewConsumerId(actor, id), "preview",
                new ExperienceApplications.Snapshot(actor, id, id, pin), text(row, "origin"), expires, login);
    }
}
