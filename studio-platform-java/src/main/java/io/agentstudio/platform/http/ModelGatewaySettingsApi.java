package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ModelGatewayStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;
import java.util.List;

/** No inference, destination or provider secret is accessible through this settings endpoint. */
public record ModelGatewaySettingsApi(ModelGateway traffic, ModelGatewayStore store) {
    private static final String SCHEMA = "model-gateway.v1.schema.json";
    private static final ContractValidator POLICY = new ContractValidator(SCHEMA, "policy");
    private static final ContractValidator RESULT = new ContractValidator(SCHEMA);

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        if (!"/api/settings/model-gateway".equals(x.getRequestURI().getPath())) return null;
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        actor.memberPrincipal();
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "MODEL_GATEWAY_INVALID");
        ModelGateway.Commit change = switch (x.getRequestMethod()) {
            case "GET" -> {
                if (x.getRequestBody().read() != -1) throw fail(400, "MODEL_GATEWAY_INVALID");
                yield null;
            }
            case "PUT" -> update(x, actor);
            default -> throw fail(405, "METHOD_NOT_ALLOWED");
        };
        try {
            JsonNode result = ConfigurationStore.JSON.valueToTree(traffic.settings(change));
            if (!RESULT.valid(result)) throw fail(503, "MODEL_GATEWAY_UNAVAILABLE");
            return HttpApi.ok(result);
        } catch (ConfigurationStore.Failure failure) {
            throw failure;
        } catch (Exception unavailable) {
            throw fail(503, "MODEL_GATEWAY_UNAVAILABLE");
        }
    }

    private ModelGateway.Commit update(HttpExchange x, Accounts.Actor actor) throws Exception {
        var keys = x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of());
        if (keys.size() != 1 || !keys.get(0).matches("[0-9a-f-]{36}")
                || !RequestFields.uuid(keys.get(0)).equals(keys.get(0)))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        var body = HttpApi.body(x, 1024);
        if (!POLICY.valid(body) || !body.path("revision").isIntegralNumber()
                || body.path("revision").longValue() >= 9007199254740991L
                || (body.has("rps") && !body.path("rps").isIntegralNumber())
                || !body.path("rpm").isIntegralNumber() || !body.path("concurrency").isIntegralNumber()
                || !body.path("timeoutSeconds").isIntegralNumber())
            throw fail(400, "MODEL_GATEWAY_INVALID");
        var request = new ModelGateway.Policy(body.get("revision").longValue(), body.get("rpm").intValue(),
                body.get("concurrency").intValue(), body.get("timeoutSeconds").intValue(),
                body.has("rps") ? body.get("rps").intValue() : ModelGateway.Policy.MAX_RPS);
        return (active, minuteCalls) -> store.save(actor, keys.get(0), request, body.has("rps"), active, minuteCalls);
    }
}
