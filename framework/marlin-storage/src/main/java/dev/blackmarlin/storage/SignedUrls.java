package dev.blackmarlin.storage;

import dev.blackmarlin.core.config.Config;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signed URLs for storages the app serves itself (local and memory). They point at
 * {@code /_marlin/storage/<name>}, which {@code StorageFeature} answers after checking the HMAC.
 */
final class SignedUrls {

    static final String PATH = "/_marlin/storage/";

    private final String name;
    private final byte[] key;
    private final String baseUrl;
    private final long maxUpload;
    private final Clock clock;

    SignedUrls(String name, String signingKey, String baseUrl, long maxUpload, Clock clock) {
        this.name = name;
        this.key = signingKey == null || signingKey.isBlank() ? null : signingKey.getBytes(StandardCharsets.UTF_8);
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.maxUpload = maxUpload;
        this.clock = clock;
    }

    static SignedUrls fromConfig(Config config, String name) {
        String prefix = "marlin.storage." + name + ".";
        String signingKey = config.getString(prefix + "signing-key", "");
        if (!signingKey.isBlank() && signingKey.length() < 32) {
            throw new dev.blackmarlin.core.config.ConfigException("Config key '" + prefix + "signing-key' is too short ("
                + signingKey.length() + " characters). Use at least 32 random characters.");
        }
        return new SignedUrls(name, signingKey, config.getString(prefix + "base-url", ""),
            config.getSize(prefix + "max-upload-size", 100L << 20), Clock.systemUTC());
    }

    /** Whether a signing key is set. */
    boolean enabled() {
        return key != null;
    }

    long maxUpload() {
        return maxUpload;
    }

    URI url(String key, Duration ttl) {
        return URI.create(sign("GET", Keys.check(key), "", ttl));
    }

    PresignedUpload upload(String key, String contentType, Duration ttl) {
        Instant expires = clock.instant().plus(ttl);
        return new PresignedUpload(URI.create(sign("PUT", Keys.check(key), contentType, ttl)), "PUT",
            Map.of("Content-Type", contentType), expires);
    }

    private String sign(String method, String key, String contentType, Duration ttl) {
        if (this.key == null) {
            throw new StorageException("Storage '" + name + "' can't sign URLs without a key. Set marlin.storage." + name
                + ".signing-key to at least 32 random characters.");
        }
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("A signed URL needs a positive lifetime, such as Duration.ofMinutes(15).");
        }
        long expires = clock.instant().plus(ttl).getEpochSecond();
        return baseUrl + PATH + name + "?key=" + encode(key) + "&expires=" + expires
            + "&signature=" + signature(method, key, contentType, expires);
    }

    /** Whether a request's signature is valid and unexpired. */
    boolean verify(String method, String key, String contentType, String expires, String signature) {
        if (this.key == null || key == null || expires == null || signature == null) {
            return false;
        }
        long at;
        try {
            at = Long.parseLong(expires);
        } catch (NumberFormatException e) {
            return false;
        }
        if (clock.instant().getEpochSecond() > at) {
            return false;
        }
        String expected = signature(method, key, contentType, at);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), signature.getBytes(StandardCharsets.US_ASCII));
    }

    private String signature(String method, String key, String contentType, long expires) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.key, "HmacSHA256"));
            String message = name + "\n" + method + "\n" + key + "\n" + expires + "\n" + dev.blackmarlin.core.http.MediaTypes.essence(contentType);
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is missing from this JDK", e);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
    }
}
