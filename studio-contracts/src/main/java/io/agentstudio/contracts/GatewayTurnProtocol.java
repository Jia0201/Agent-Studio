package io.agentstudio.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.Map;

/** Shared, versioned execution gateway commands and explicit pre-admission rejections. */
public final class GatewayTurnProtocol {
    private static final String SCHEMA = "gateway-turn.v1.schema.json";
    private static final ContractValidator COMMAND = new ContractValidator(SCHEMA);
    private static final ContractValidator DRAFT = new ContractValidator("agent-builder.v1.schema.json", "draft");
    private static final ContractValidator REJECTION = new ContractValidator(SCHEMA, "rejected");
    private static final Map<String, Integer> REJECTIONS = Map.of(
            "INVALID_GATEWAY_TURN", 400,
            "GATEWAY_SCOPE_DENIED", 403,
            "SESSION_FILES_DISABLED", 403,
            "SANDBOX_SESSION_BUSY", 409,
            "SANDBOX_SESSION_CLOSED", 409,
            "RUNTIME_SESSION_BUSY", 409,
            "RUNTIME_SESSION_CLOSED", 409,
            "RUNTIME_BINDING_MISMATCH", 409,
            "SANDBOX_AT_CAPACITY", 503);

    private GatewayTurnProtocol() {}

    public static boolean validCommand(JsonNode command) {
        if (!COMMAND.valid(command)) return false;
        var context = command.at("/turn/builderContext");
        return context.isMissingNode() || DRAFT.valid(context.get("draft"));
    }

    public static boolean knownRejection(String code) {
        return code != null && REJECTIONS.containsKey(code);
    }

    public static JsonNode rejection(String code) {
        if (!knownRejection(code)) throw new IllegalArgumentException("Unknown gateway rejection");
        return JsonNodeFactory.instance.objectNode().put("accepted", false).put("code", code);
    }

    /** An unrecognized or malformed failure cannot prove that nothing was executed. */
    public static int rejectionStatus(JsonNode response) {
        if (response == null || !response.path("accepted").isBoolean()
                || response.get("accepted").booleanValue() || !REJECTION.valid(response)) return 0;
        return REJECTIONS.getOrDefault(response.path("code").textValue(), 0);
    }
}
