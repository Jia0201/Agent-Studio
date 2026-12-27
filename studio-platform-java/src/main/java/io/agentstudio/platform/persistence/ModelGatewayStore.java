package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGateway.Policy;
import io.agentstudio.contracts.model.ModelGateway.Saved;
import io.agentstudio.contracts.model.ModelGateway.Snapshot;
import io.agentstudio.contracts.model.ModelGateway.Totals;
import java.util.List;
import java.util.Map;

/** Single platform-wide policy. The caller must check both administrator and membership roles. */
public record ModelGatewayStore(Jdbc db) implements ModelGateway.Store {
    private static final long ID = 1326339588096000101L;
    // This single policy row can temporarily predate the additive rps migration.
    private static final String READ = "SELECT * FROM studio_model_gateway WHERE id=?";

    private static Policy policy(Map<String, Object> row) {
        // Mirror the upgrade script until the existing platform database is migrated.
        long revision = number(row, "revision");
        long concurrency = number(row, "max_concurrency");
        if (concurrency == 0 || (revision == 0 && concurrency == 64)) concurrency = Policy.DEFAULT_CONCURRENCY;
        return new Policy(revision, cappedRate(number(row, "rpm"), Policy.MAX_RPM),
                Math.toIntExact(Math.min(concurrency, Policy.MAX_CONCURRENCY)),
                Math.toIntExact(number(row, "timeout_seconds")),
                row.containsKey("rps") ? cappedRate(number(row, "rps"), Policy.MAX_RPS) : Policy.MAX_RPS);
    }

    private static int cappedRate(long stored, int ceiling) {
        return stored == 0 ? ceiling : Math.toIntExact(Math.min(stored, ceiling));
    }

    private static Snapshot receipt(String json) throws Exception {
        var value = ConfigurationStore.JSON.readTree(json);
        if (value.get("policy") instanceof ObjectNode policy && !policy.has("rps"))
            policy.put("rps", Policy.MAX_RPS);
        return ConfigurationStore.JSON.treeToValue(value, Snapshot.class);
    }

    @Override public Policy load() throws Exception {
        return db.read(c -> policy(one(c, READ, ID)));
    }

    public Saved save(AuditActor actor, String key, Policy request, boolean setRps, int active, long minuteCalls)
            throws Exception {
        var scope = ConfigurationStore.hash(json(List.of("model.gateway", actor.tenantId(), actor.spaceId())));
        ObjectNode payload = ConfigurationStore.JSON.valueToTree(request);
        if (!setRps) payload.remove("rps"); // Preserve idempotency hashes from older clients.
        var digest = ConfigurationStore.hash(json(payload));
        return db.tx(c -> {
            var row = one(c, READ + " FOR UPDATE", ID);
            var current = policy(row);
            var prior = one(c, """
                    SELECT digest,response_json FROM studio_biz_request_view
                    WHERE actor_id=? AND scope_id=? AND request_key=?
                    """, actor.userId(), scope, key);
            if (prior != null) {
                if (!digest.equals(text(prior, "digest"))) throw fail(409, "MODEL_GATEWAY_CONFLICT");
                return new Saved(current, receipt(text(prior, "response_json")));
            }
            if (current.revision() != request.revision()) throw fail(409, "MODEL_GATEWAY_CONFLICT");
            var next = new Policy(request.revision() + 1, request.rpm(), request.concurrency(),
                    request.timeoutSeconds(), setRps ? request.rps() : current.rps());
            if (!row.containsKey("rps") && next.rps() != Policy.MAX_RPS) throw fail(503, "MODEL_GATEWAY_UNAVAILABLE");
            int changed = row.containsKey("rps") ? update(c, """
                    UPDATE studio_model_gateway SET revision=?,rpm=?,rps=?,
                    max_concurrency=?,timeout_seconds=? WHERE id=? AND revision=?
                    """, next.revision(), next.rpm(), next.rps(), next.concurrency(),
                    next.timeoutSeconds(), ID, current.revision()) : update(c, """
                    UPDATE studio_model_gateway SET revision=?,rpm=?,
                    max_concurrency=?,timeout_seconds=? WHERE id=? AND revision=?
                    """, next.revision(), next.rpm(), next.concurrency(),
                    next.timeoutSeconds(), ID, current.revision());
            if (changed != 1) throw fail(409, "MODEL_GATEWAY_CONFLICT");
            var receipt = new Snapshot(next, new ModelGateway.Metrics(number(row, "call_count"),
                    number(row, "failure_count"), number(row, "limited_count"), number(row, "token_count"),
                    number(row, "reported_count"), active, minuteCalls));
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, actor.userId(), scope, key, digest, document(c, json(receipt)));
            audit(c, actor, "model.gateway.update", Long.toString(next.revision()));
            return new Saved(next, receipt);
        });
    }

    @Override public Totals totals() throws Exception {
        return db.read(c -> {
            var row = one(c, """
                    SELECT call_count,failure_count,limited_count,token_count,reported_count
                    FROM studio_model_gateway WHERE id=?
                    """, ID);
            return new Totals(number(row, "call_count"), number(row, "failure_count"),
                    number(row, "limited_count"), number(row, "token_count"), number(row, "reported_count"));
        });
    }

    @Override public void add(Totals delta) throws Exception {
        db.tx(c -> {
            if (update(c, """
                    UPDATE studio_model_gateway SET call_count=call_count+?,failure_count=failure_count+?,
                    limited_count=limited_count+?,token_count=token_count+?,reported_count=reported_count+?
                    WHERE id=?
                    """, delta.calls(), delta.failures(), delta.limited(), delta.tokens(), delta.reported(), ID) != 1)
                throw fail(503, "MODEL_GATEWAY_UNAVAILABLE");
            return null;
        });
    }
}
