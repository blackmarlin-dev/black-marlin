package dev.blackmarlin.webhooks;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signatures in the <a href="https://www.standardwebhooks.com">Standard Webhooks</a> format, which
 * {@link Webhooks} sends and {@code @VerifyWebhook("standard")} checks: an HMAC-SHA256 of
 * {@code id.timestamp.body} with the secret's key, in the {@code webhook-signature} header as
 * {@code v1,<base64>}. Secrets are {@code whsec_} and the key in base64.
 *
 * <p>Use it in a test to sign a request as a sender would:
 * <pre>{@code
 * String signature = StandardWebhooks.sign(List.of(secret), "msg_1", now.getEpochSecond(), body);
 * }</pre>
 */
public final class StandardWebhooks {

    /** The header with the delivery's id, the same on every attempt. */
    public static final String ID = "webhook-id";
    /** The header with the attempt's time, in seconds since 1970. */
    public static final String TIMESTAMP = "webhook-timestamp";
    /** The header with one or more {@code v1,<base64>} signatures, separated by spaces. */
    public static final String SIGNATURE = "webhook-signature";

    private static final String PREFIX = "whsec_";
    private static final SecureRandom RANDOM = new SecureRandom();

    private StandardWebhooks() {
    }

    /** A new secret: {@code whsec_} and 24 random bytes in base64. */
    public static String newSecret() {
        byte[] key = new byte[24];
        RANDOM.nextBytes(key);
        return PREFIX + Base64.getEncoder().encodeToString(key);
    }

    /**
     * The {@code webhook-signature} header for a delivery, with one signature per secret.
     *
     * @param secrets   the secrets to sign with, such as the current one and one being rotated out
     * @param id        the {@code webhook-id}
     * @param timestamp the {@code webhook-timestamp}
     * @param body      the exact bytes sent
     * @return {@code v1,<base64>}, separated by spaces
     */
    public static String sign(List<String> secrets, String id, long timestamp, byte[] body) {
        List<String> signatures = new ArrayList<>();
        for (String secret : secrets) {
            signatures.add("v1," + Base64.getEncoder().encodeToString(hmac(key(secret), id, timestamp, body)));
        }
        return String.join(" ", signatures);
    }

    /**
     * Whether {@code header} holds a {@code v1} signature of the delivery made with {@code secret}.
     * Checks the signature only; the caller checks the timestamp is recent.
     */
    public static boolean verify(String secret, String id, long timestamp, byte[] body, String header) {
        byte[] expected = hmac(key(secret), id, timestamp, body);
        for (String part : header.trim().split("\\s+")) {
            if (!part.startsWith("v1,")) {
                continue;
            }
            byte[] given;
            try {
                given = Base64.getDecoder().decode(part.substring(3));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (MessageDigest.isEqual(expected, given)) {
                return true;
            }
        }
        return false;
    }

    /** The key in a secret: the base64 after {@code whsec_}, or the whole secret when it has no prefix. */
    static byte[] key(String secret) {
        String encoded = secret.startsWith(PREFIX) ? secret.substring(PREFIX.length()) : secret;
        try {
            return Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("A Standard Webhooks secret is whsec_ followed by base64, such as one from"
                + " StandardWebhooks.newSecret(). Check the secret's value; it isn't base64.", e);
        }
    }

    private static byte[] hmac(byte[] key, String id, long timestamp, byte[] body) {
        Mac mac = Hmac.mac("HmacSHA256", key);
        mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
        return mac.doFinal(body);
    }

    /** HMAC helpers shared with the incoming schemes. */
    static final class Hmac {

        private Hmac() {
        }

        static Mac mac(String algorithm, byte[] key) {
            try {
                Mac mac = Mac.getInstance(algorithm);
                mac.init(new SecretKeySpec(key, algorithm));
                return mac;
            } catch (NoSuchAlgorithmException | InvalidKeyException e) {
                throw new IllegalStateException("This JVM can't compute " + algorithm + ": " + e.getMessage(), e);
            }
        }
    }
}
