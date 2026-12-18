package dev.blackmarlin.aws;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AWS Signature Version 4, the signing S3 and most AWS APIs require: request headers and
 * presigned URLs.
 *
 * <p>marlin-storage's S3 storage and marlin-secrets' Secrets Manager source use it for every
 * request. To call another AWS API with marlin-client, add {@link #interceptor()}:
 *
 * <pre>{@code
 * SigV4 aws = new SigV4(AwsCredentialsProvider.standard(), "eu-west-1", "sqs");
 * Http sqs = Http.builder().baseUrl("https://sqs.eu-west-1.amazonaws.com").intercept(aws.interceptor()).build();
 * }</pre>
 *
 * <p>Each request is signed with the provider's current credentials, so temporary credentials
 * from a role are refreshed without a restart.
 */
public final class SigV4 {

    /** The payload hash for a body that isn't hashed, such as a streamed upload. */
    public static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";

    /** The SHA-256 of an empty body. */
    public static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /** The longest a presigned URL may last. */
    public static final Duration MAX_EXPIRY = Duration.ofDays(7);

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final AwsCredentialsProvider credentials;
    private final String region;
    private final String service;
    private final Clock clock;

    /**
     * @param accessKey    the access key id
     * @param secretKey    the secret access key
     * @param sessionToken the session token of temporary credentials, or {@code null}
     * @param region       the region, such as {@code us-east-1}
     * @param service      the service, such as {@code s3}
     */
    public SigV4(String accessKey, String secretKey, String sessionToken, String region, String service) {
        this(AwsCredentialsProvider.of(new AwsCredentials(accessKey, secretKey, sessionToken, null)), region, service);
    }

    /**
     * @param credentials where the credentials come from, such as
     *                    {@link AwsCredentialsProvider#standard()}
     * @param region      the region, such as {@code us-east-1}
     * @param service     the service, such as {@code secretsmanager}
     */
    public SigV4(AwsCredentialsProvider credentials, String region, String service) {
        this(credentials, region, service, Clock.systemUTC());
    }

    SigV4(String accessKey, String secretKey, String sessionToken, String region, String service, Clock clock) {
        this(AwsCredentialsProvider.of(new AwsCredentials(accessKey, secretKey, sessionToken, null)), region, service, clock);
    }

    SigV4(AwsCredentialsProvider credentials, String region, String service, Clock clock) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.region = Objects.requireNonNull(region, "region");
        this.service = Objects.requireNonNull(service, "service");
        this.clock = clock;
    }

    /**
     * Signs a request. Send the headers it returns with the request, along with {@code headers}.
     *
     * @param method      the HTTP method
     * @param uri         the full URL, with its query encoded
     * @param headers     the headers to sign besides {@code Host}, such as {@code Content-Type} and
     *                    {@code Range}
     * @param payloadHash the body's SHA-256 in hex ({@link #sha256Hex(byte[])}), or
     *                    {@link #UNSIGNED_PAYLOAD}
     * @return the headers to add: {@code Authorization}, {@code x-amz-date},
     *         {@code x-amz-content-sha256} and, with temporary credentials,
     *         {@code x-amz-security-token}
     */
    public Map<String, String> sign(String method, URI uri, Map<String, String> headers, String payloadHash) {
        AwsCredentials keys = credentials.credentials();
        String time = TIME.format(clock.instant());
        Map<String, String> added = new LinkedHashMap<>();
        added.put("x-amz-date", time);
        added.put("x-amz-content-sha256", payloadHash);
        if (keys.sessionToken() != null) {
            added.put("x-amz-security-token", keys.sessionToken());
        }
        TreeMap<String, String> signed = new TreeMap<>();
        signed.put("host", host(uri));
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value));
        signed.putAll(added);
        String signedHeaders = String.join(";", signed.keySet());
        String scope = scope(time);
        String canonical = method + "\n" + canonicalPath(uri) + "\n" + canonicalQuery(uri.getRawQuery()) + "\n"
            + canonicalHeaders(signed) + "\n" + signedHeaders + "\n" + payloadHash;
        added.put("Authorization", ALGORITHM + " Credential=" + keys.accessKey() + "/" + scope + ", SignedHeaders=" + signedHeaders
            + ", Signature=" + signature(keys, time, scope, canonical));
        return added;
    }

    /**
     * A URL that makes the request without credentials until it expires. The client must send
     * {@code headers} with the same values. With temporary credentials the URL stops working when
     * they expire, even if {@code expires} is later.
     *
     * @param method  the HTTP method
     * @param uri     the full URL, with its query encoded
     * @param headers headers the client must send, such as {@code Content-Type}
     * @param expires how long it works, at most {@link #MAX_EXPIRY}
     * @return the presigned URL
     */
    public URI presign(String method, URI uri, Map<String, String> headers, Duration expires) {
        if (expires.isNegative() || expires.isZero() || expires.compareTo(MAX_EXPIRY) > 0) {
            throw new IllegalArgumentException("A presigned URL lasts between 1 second and 7 days, not " + expires
                + ". Pick a lifetime in that range, such as Duration.ofMinutes(15).");
        }
        AwsCredentials keys = credentials.credentials();
        String time = TIME.format(clock.instant());
        String scope = scope(time);
        TreeMap<String, String> signed = new TreeMap<>();
        signed.put("host", host(uri));
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value));
        String signedHeaders = String.join(";", signed.keySet());
        StringBuilder query = new StringBuilder(uri.getRawQuery() == null ? "" : uri.getRawQuery() + "&");
        query.append("X-Amz-Algorithm=").append(ALGORITHM)
            .append("&X-Amz-Credential=").append(encode(keys.accessKey() + "/" + scope, true))
            .append("&X-Amz-Date=").append(time)
            .append("&X-Amz-Expires=").append(expires.toSeconds())
            .append("&X-Amz-SignedHeaders=").append(encode(signedHeaders, true));
        if (keys.sessionToken() != null) {
            query.append("&X-Amz-Security-Token=").append(encode(keys.sessionToken(), true));
        }
        String canonical = method + "\n" + canonicalPath(uri) + "\n" + canonicalQuery(query.toString()) + "\n"
            + canonicalHeaders(signed) + "\n" + signedHeaders + "\n" + UNSIGNED_PAYLOAD;
        query.append("&X-Amz-Signature=").append(signature(keys, time, scope, canonical));
        String base = uri.toString();
        int cut = base.indexOf('?');
        return URI.create((cut < 0 ? base : base.substring(0, cut)) + "?" + query);
    }

    /**
     * A marlin-client interceptor that signs each request, hashing its body. It signs
     * {@code Host}, {@code Content-Type}, {@code Content-MD5}, {@code Range} and every
     * {@code x-amz-*} header.
     *
     * @return the interceptor
     */
    public dev.blackmarlin.client.Interceptor interceptor() {
        return (request, chain) -> {
            Map<String, String> headers = new LinkedHashMap<>();
            request.headers().forEach((name, values) -> {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("content-type") || lower.equals("content-md5") || lower.equals("range")
                    || lower.startsWith("x-amz-") && !lower.equals("x-amz-date") && !lower.equals("x-amz-content-sha256")) {
                    headers.put(lower, String.join(",", values));
                }
            });
            byte[] body = request.body();
            sign(request.method(), request.uri(), headers, body == null ? EMPTY_SHA256 : sha256Hex(body))
                .forEach(request::header);
            return chain.proceed(request);
        };
    }

    /** The SHA-256 of {@code bytes}, in lowercase hex. */
    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", e);
        }
    }

    /**
     * Percent-encodes {@code value} the way SigV4 expects: everything but letters, digits and
     * {@code -_.~} is encoded, and {@code /} too unless {@code slash} is false.
     *
     * @param value the text
     * @param slash whether to encode {@code /}; false for an S3 key in a path
     * @return the encoded text
     */
    public static String encode(String value, boolean slash) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.' || c == '~'
                || c == '/' && !slash) {
                out.append(c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                    .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }

    /** The Host header Java's HTTP client sends for {@code uri}: the port only when it isn't the default. */
    static String host(URI uri) {
        int port = uri.getPort();
        boolean standard = port == -1 || "https".equalsIgnoreCase(uri.getScheme()) && port == 443
            || "http".equalsIgnoreCase(uri.getScheme()) && port == 80;
        return standard ? uri.getHost() : uri.getHost() + ":" + port;
    }

    private String scope(String time) {
        return time.substring(0, 8) + "/" + region + "/" + service + "/aws4_request";
    }

    private String signature(AwsCredentials keys, String time, String scope, String canonical) {
        String toSign = ALGORITHM + "\n" + time + "\n" + scope + "\n" + sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
        byte[] key = hmac(("AWS4" + keys.secretKey()).getBytes(StandardCharsets.UTF_8), time.substring(0, 8));
        key = hmac(key, region);
        key = hmac(key, service);
        key = hmac(key, "aws4_request");
        return HexFormat.of().formatHex(hmac(key, toSign));
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is missing from this JDK", e);
        }
    }

    private static String canonicalPath(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isEmpty() ? "/" : path;
    }

    /** Sorts the query by name, then value, each decoded and encoded again the SigV4 way. */
    private static String canonicalQuery(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String part : raw.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String name = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? "" : part.substring(eq + 1);
            pairs.add(new String[] {encode(decode(name), true), encode(decode(value), true)});
        }
        pairs.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        StringBuilder out = new StringBuilder();
        for (String[] pair : pairs) {
            if (!out.isEmpty()) {
                out.append('&');
            }
            out.append(pair[0]).append('=').append(pair[1]);
        }
        return out.toString();
    }

    private static String canonicalHeaders(TreeMap<String, String> headers) {
        StringBuilder out = new StringBuilder();
        headers.forEach((name, value) -> out.append(name).append(':').append(value.strip().replaceAll("\\s+", " ")).append('\n'));
        return out.toString();
    }

    /** Percent-decoding that leaves {@code +} alone, unlike URLDecoder. */
    private static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        byte[] out = new byte[value.length()];
        int n = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                out[n++] = (byte) Integer.parseInt(value, i + 1, i + 3, 16);
                i += 2;
            } else {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) {
                    if (n == out.length) {
                        out = java.util.Arrays.copyOf(out, out.length * 2 + 4);
                    }
                    out[n++] = b;
                }
            }
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }
}
