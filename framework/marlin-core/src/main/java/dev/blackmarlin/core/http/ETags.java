package dev.blackmarlin.core.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;

/**
 * ETags on JSON answers to GET and HEAD (ADR 0043). The ETag is a hash of the body, and a request
 * whose {@code If-None-Match} lists it is answered 304, without a body, so a client that already
 * has the data doesn't download it again. On unless {@code marlin.http.etags} is false. A handler
 * that sets its own {@code ETag} header keeps it.
 *
 * <p>A module that hands out a value with a known version, such as a {@code @Cached} entry, offers
 * it with {@link #offer}. A route that answers with exactly that object then gets the version as
 * its ETag, and when the client already has it, the answer is a 304 without the value being
 * written as JSON at all.
 */
public final class ETags {

    /** The setting that turns them off: {@code marlin.http.etags: false}. */
    public static final String ENABLED = "marlin.http.etags";

    private ETags() {
    }

    /**
     * Offers {@code version} as the ETag of an answer that is exactly {@code value}, the same
     * object, during the current request. Does nothing outside a request.
     *
     * @param value   a value the request may answer with
     * @param version a version that changes whenever the value does, made of letters, digits,
     *                {@code .}, {@code -} and {@code _}
     */
    public static void offer(Object value, String version) {
        if (value == null || version == null) {
            return;
        }
        if (!version.chars().allMatch(c -> Character.isLetterOrDigit(c) && c < 0x80 || c == '.' || c == '-' || c == '_')) {
            throw new IllegalArgumentException("An ETag version is letters, digits, '.', '-' and '_', not \"" + version
                + "\". Hash anything else first.");
        }
        if (RequestScope.CURRENT.isBound() && RequestScope.CURRENT.get() instanceof DefaultContext ctx) {
            ctx.offerVersion(value, version);
        }
    }

    /**
     * Copied for each body: cloning skips the provider lookup and reflective construction that
     * {@code MessageDigest.getInstance} does on every call (ADR 0046).
     */
    private static final MessageDigest SHA_256 = sha256();

    /** The ETag of a body: the first 128 bits of its SHA-256, quoted. */
    static String of(byte[] body) {
        MessageDigest sha;
        try {
            sha = (MessageDigest) SHA_256.clone();
        } catch (CloneNotSupportedException e) {
            sha = sha256();
        }
        byte[] digest = sha.digest(body);
        return quoted(Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest, 16)));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("This JVM has no SHA-256, which every Java runtime must have.", e);
        }
    }

    /** The ETag of an offered version. */
    static String ofVersion(String version) {
        return quoted("v" + version);
    }

    private static String quoted(String tag) {
        return "\"" + tag + "\"";
    }

    /** Whether an {@code If-None-Match} header lists {@code etag}, compared weakly, or is {@code *}. */
    static boolean listed(String header, String etag) {
        String bare = etag.startsWith("W/") ? etag.substring(2) : etag;
        for (String candidate : header.split(",")) {
            String c = candidate.strip();
            if (c.equals("*") || (c.startsWith("W/") ? c.substring(2) : c).equals(bare)) {
                return true;
            }
        }
        return false;
    }

    /** A version for text, such as a value stored as JSON: a hash of it, in version characters. */
    public static String versionOf(String text) {
        return of(text.getBytes(StandardCharsets.UTF_8)).replace("\"", "");
    }
}
