package io.agentstudio.platform.observability;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.agentstudio.platform.config.PlatformConfiguration;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The separate workbench credential only authorizes redacted turn previews. */
public final class TurnAccess {
    static final String HEADER = "X-Studio-Turn-Signature";
    private final SecretKeySpec key;

    private TurnAccess(SecretKeySpec key) {
        this.key = key;
    }

    public static TurnAccess from(PlatformConfiguration config) {
        String secret = config.value("STUDIO_OBS_TURN_SECRET");
        if (secret == null) return new TurnAccess(null);
        String proxy = config.value("STUDIO_OBS_PROXY_SECRET");
        if (secret.strip().getBytes(UTF_8).length < 32
                || (proxy != null && proxy.strip().equals(secret.strip())))
            throw new IllegalArgumentException(
                    "STUDIO_OBS_TURN_SECRET requires an independent key of at least 32 bytes");
        return new TurnAccess(new SecretKeySpec(secret.strip().getBytes(UTF_8), "HmacSHA256"));
    }

    public boolean enabled() {
        return key != null;
    }

    public String signIngest(String tenant, String workspace, byte[] rawBody) {
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawBody));
            return sign(String.join("\n", "POST", "/v1/spans", tenant, workspace, digest));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Turn preview digest unavailable", unavailable);
        }
    }

    String sign(String canonical) {
        if (key == null) throw new IllegalStateException("Turn signing is disabled");
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(("studio-obs-turn-v1\n" + canonical).getBytes(UTF_8)));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Turn preview signature unavailable", unavailable);
        }
    }
}
