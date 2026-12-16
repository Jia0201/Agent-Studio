package io.agentstudio.platform.models;

import com.fasterxml.jackson.databind.JsonNode;

import okhttp3.Call;

/** Hold only a potential credential prefix across SSE deltas. Never emit a complete reflected key. */
final class CredentialSafeStream implements ModelProvider.Sink {
    private final ModelProvider.Sink downstream;
    private final String secret;
    private final int[] fallback;
    private int matched;

    CredentialSafeStream(String secret, ModelProvider.Sink downstream) {
        if (secret == null || secret.isBlank()) throw new IllegalArgumentException("Missing credential");
        this.downstream = downstream;
        this.secret = secret;
        this.fallback = new int[secret.length()];
        for (int i = 1, prefix = 0; i < secret.length(); i++) {
            while (prefix > 0 && secret.charAt(i) != secret.charAt(prefix))
                prefix = fallback[prefix - 1];
            if (secret.charAt(i) == secret.charAt(prefix)) prefix++;
            fallback[i] = prefix;
        }
    }

    @Override
    public void call(Call call) {
        downstream.call(call);
    }

    @Override
    public void usage(JsonNode raw) throws Exception {
        var safe = ModelMediaProvider.safeUsage(raw);
        if (!safe.isEmpty()) downstream.usage(safe);
    }

    @Override
    public void delta(String text) throws Exception {
        var safe = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            while (matched > 0 && ch != secret.charAt(matched)) {
                int prefix = fallback[matched - 1];
                safe.append(secret, 0, matched - prefix);
                matched = prefix;
            }
            if (ch != secret.charAt(matched)) {
                safe.append(ch);
            } else if (++matched == secret.length()) {
                safe.append("[REDACTED]");
                matched = 0;
            }
        }
        if (!safe.isEmpty()) downstream.delta(safe.toString());
    }

    void finish() throws Exception {
        if (matched > 0) downstream.delta(secret.substring(0, matched));
        matched = 0;
    }
}
