package dev.blackmarlin.security;

import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HS256 JSON Web Tokens, using only the JDK. Signing is for tests and local tools; production
 * tokens usually come from an identity provider (OIDC support is planned).
 */
public final class Jwt {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private Jwt() {
    }

    public static String sign(Map<String, Object> claims, String secret) {
        String header = ENCODER.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = ENCODER.encodeToString(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        return signingInput + "." + ENCODER.encodeToString(hmac(signingInput, secret));
    }

    /** Verifies the signature and returns the claims. Throws {@link IllegalArgumentException} if invalid. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> verify(String token, String secret) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new IllegalArgumentException("Malformed token");
        }
        Map<String, Object> header = (Map<String, Object>) Json.parse(new String(DECODER.decode(parts[0]), StandardCharsets.UTF_8));
        if (!"HS256".equals(header.get("alg"))) {
            throw new IllegalArgumentException("Unsupported algorithm " + header.get("alg"));
        }
        byte[] expected = hmac(parts[0] + "." + parts[1], secret);
        if (!MessageDigest.isEqual(expected, DECODER.decode(parts[2]))) {
            throw new IllegalArgumentException("Bad signature");
        }
        return (Map<String, Object>) Json.parse(new String(DECODER.decode(parts[1]), StandardCharsets.UTF_8));
    }

    private static byte[] hmac(String input, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
