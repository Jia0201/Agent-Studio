package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;

/** Model parameters and Agent definitions contain references. Secret fields belong to the vault. */
public final class ConfigurationSecrets {
    private static final Set<String> BLOCKED = Set.of("apikey", "xapikey", "xgoogapikey",
            "secretkey", "authorization", "proxyauthorization", "bearertoken", "accesstoken",
            "refreshtoken", "clientsecret", "privatekey", "password", "secret", "token");

    private ConfigurationSecrets() {}

    public static void check(JsonNode value) {
        check(value, 0);
    }

    private static void check(JsonNode value, int depth) {
        if (depth > 64) throw Jdbc.fail(400, "CONFIGURATION_TOO_DEEP");
        if (value.isArray()) {
            for (var child : value) check(child, depth + 1);
        } else if (value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String name = field.getKey().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (BLOCKED.contains(name)) throw Jdbc.fail(400, "USE_CREDENTIAL_REFERENCE");
                check(field.getValue(), depth + 1);
            }
        }
    }
}
