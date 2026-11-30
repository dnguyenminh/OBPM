package com.platform.bpm.core.dispatch;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class HmacSigner {

    private static final String HMAC_ALG = "HmacSHA256";

    private HmacSigner() {
    }

    public static String sign(String secret, String timestampEpochSec, String rawBody) {
        try {
            String signingInput = timestampEpochSec + "." + rawBody;
            Mac mac = Mac.getInstance(HMAC_ALG);
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG);
            mac.init(keySpec);
            byte[] digest = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            return "sha256=" + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    public static boolean verify(String secret, String timestampEpochSec, String rawBody, String providedSignature) {
        if (providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        String expected = sign(secret, timestampEpochSec, rawBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedSignature.getBytes(StandardCharsets.UTF_8)
        );
    }
}
