package dev.blackmarlin.security;

import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * JSON Web Tokens with JDK crypto. Signing is for tests and local tools; production tokens
 * usually come from an identity provider, verified by {@link JwtAuthenticator}.
 */
public final class Jwt {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    /** A token split into its parts, before its signature is checked. */
    record Parsed(Map<String, Object> header, Map<String, Object> claims, byte[] signingInput, byte[] signature) {
    }

    private Jwt() {
    }

    /** An HS256 token signed with {@code secret}. */
    public static String sign(Map<String, Object> claims, String secret) {
        return sign(claims, JwtAlgorithm.HS256, secretKey(secret), null);
    }

    /** A token signed with a private key: RS256/384/512 for RSA keys, ES256/384/512 for EC keys. */
    public static String sign(Map<String, Object> claims, JwtAlgorithm algorithm, PrivateKey key, String kid) {
        return sign(claims, algorithm, (Key) key, kid);
    }

    private static String sign(Map<String, Object> claims, JwtAlgorithm algorithm, Key key, String kid) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", algorithm.name());
        header.put("typ", "JWT");
        if (kid != null) {
            header.put("kid", kid);
        }
        String input = encode(Json.write(header)) + "." + encode(Json.write(claims));
        byte[] data = input.getBytes(StandardCharsets.US_ASCII);
        try {
            byte[] signature;
            if (algorithm.family() == JwtAlgorithm.Family.HMAC) {
                Mac mac = Mac.getInstance(algorithm.jca());
                mac.init(key);
                signature = mac.doFinal(data);
            } else {
                Signature signer = Signature.getInstance(algorithm.jca());
                signer.initSign((PrivateKey) key);
                signer.update(data);
                signature = signer.sign();
            }
            return input + "." + ENCODER.encodeToString(signature);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Can't sign with " + algorithm + ": " + e.getMessage(), e);
        }
    }

    /** Splits and decodes a token. Throws {@link IllegalArgumentException} when it isn't a JWS in compact form. */
    @SuppressWarnings("unchecked")
    static Parsed parse(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[2].isEmpty()) {
            throw new IllegalArgumentException("it isn't a signed JWT (header.payload.signature)");
        }
        try {
            Object header = Json.parse(new String(DECODER.decode(parts[0]), StandardCharsets.UTF_8));
            Object claims = Json.parse(new String(DECODER.decode(parts[1]), StandardCharsets.UTF_8));
            if (!(header instanceof Map<?, ?>) || !(claims instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("its header or payload isn't a JSON object");
            }
            return new Parsed((Map<String, Object>) header, (Map<String, Object>) claims,
                (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII), DECODER.decode(parts[2]));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(e.getMessage() == null ? "it isn't valid base64url JSON" : e.getMessage(), e);
        }
    }

    /** True when the token's signature was made with {@code key} using {@code algorithm}. */
    static boolean verify(Parsed token, JwtAlgorithm algorithm, Key key) {
        if (!algorithm.accepts(key)) {
            return false;
        }
        try {
            if (algorithm.family() == JwtAlgorithm.Family.HMAC) {
                Mac mac = Mac.getInstance(algorithm.jca());
                mac.init(key);
                return MessageDigest.isEqual(mac.doFinal(token.signingInput()), token.signature());
            }
            Signature verifier = Signature.getInstance(algorithm.jca());
            verifier.initVerify((PublicKey) key);
            verifier.update(token.signingInput());
            return verifier.verify(token.signature());
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    static SecretKey secretKey(String secret) {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    private static String encode(String json) {
        return ENCODER.encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
