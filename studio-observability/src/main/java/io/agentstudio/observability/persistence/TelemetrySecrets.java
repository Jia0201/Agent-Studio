package io.agentstudio.observability.persistence;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Final storage boundary. Credential filtering is independent of the PII display preference. */
final class TelemetrySecrets {
    private static final String HIDDEN = "[REDACTED]";
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?:authorization|apikey|accesstoken|refreshtoken|bearertoken|privatekey|password|"
                    + "clientsecret|secretkey|sessioncookie|cookie|credentialsecret|authToken)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SECRET_VALUE = Pattern.compile(
            "(?i)\\b(?:bearer|basic)\\s+\\S+|\\bsk-(?:proj-|ant-)?[a-z0-9_-]{16,}"
                    + "|\\basv2_[a-z0-9_-]{36,}|-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----"
                    + "|(?:api[-_ ]?key|password|authorization|token|secret|cookie)[\\s\"']*[:=]"
                    + "|\\b[a-z][a-z0-9+.-]{0,31}://[^\\s/@:]*:[^\\s/@]+@");

    private TelemetrySecrets() {}

    private static boolean sensitiveName(String field) {
        if (field == null) return false;
        String name = field.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return name.equals("token") || name.equals("secret") || SECRET_NAME.matcher(name).find();
    }

    static Object protect(String field, Object value) {
        if (value == null) return null;
        if (sensitiveName(field)) return HIDDEN;
        if (value instanceof String text && SECRET_VALUE.matcher(text).find()) return HIDDEN;
        if (value instanceof Map<?, ?> map && map.containsKey("value")
                && (map.get("key") instanceof String k && sensitiveName(k)
                        || map.get("name") instanceof String n && sensitiveName(n))) return HIDDEN;
        return value;
    }

    static String field(String name) {
        if (name != null && SECRET_VALUE.matcher(name).find())
            throw new IllegalArgumentException("Unsafe observation field name");
        return name;
    }
}
