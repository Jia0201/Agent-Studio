package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;

/** Test support for the subset of MySQL JSON_VALUE paths used by workspace directories. */
public final class H2Json {
    private H2Json() {}

    public static final String INSTALL =
            "CREATE ALIAS JSON_VALUE FOR 'io.agentstudio.platform.persistence.H2Json.jsonValue'";

    public static String jsonValue(String encoded, String path) throws Exception {
        if (encoded == null) return null;
        JsonNode value = ConfigurationStore.JSON.readTree(encoded);
        for (String part : path.substring(2).split("\\.")) value = value.path(part);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }
}
