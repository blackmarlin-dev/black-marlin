package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

/**
 * Gzip for response bodies (ADR 0052), off unless {@code marlin.server.compression.enabled} is
 * true. Both engines send what this returns, so they compress alike.
 *
 * <p>A body is compressed when the client accepts gzip, the body is at least {@code min-size},
 * its type is listed in {@code types}, and the result is smaller. Streamed bodies (files,
 * server-sent events), {@code 206} answers, answers that set a cookie (where secrets sit beside
 * reflected input, the BREACH attack), and answers marked {@link Context#noCompression()} go out
 * as they are.
 */
final class Compression {

    static final String ENABLED = "marlin.server.compression.enabled";
    static final String MIN_SIZE = "marlin.server.compression.min-size";
    static final String TYPES = "marlin.server.compression.types";

    static final List<String> DEFAULT_TYPES = List.of("application/json", "application/problem+json", "text/html",
        "text/plain", "text/css", "text/javascript", "application/javascript", "image/svg+xml");

    static final Compression OFF = new Compression(false, 0, Set.of());

    private final boolean enabled;
    private final long minSize;
    private final Set<String> types;

    private Compression(boolean enabled, long minSize, Set<String> types) {
        this.enabled = enabled;
        this.minSize = minSize;
        this.types = types;
    }

    static Compression from(Config config) {
        if (config == null || !config.getBoolean(ENABLED, false)) {
            return OFF;
        }
        long minSize = config.getSize(MIN_SIZE, 1024);
        List<String> listed = config.getList(TYPES);
        Set<String> types = (listed.isEmpty() ? DEFAULT_TYPES : listed).stream()
            .map(t -> t.strip().toLowerCase(Locale.ROOT)).filter(t -> !t.isEmpty()).collect(Collectors.toUnmodifiableSet());
        return new Compression(true, minSize, types);
    }

    /**
     * The body to send, compressed when it should be, adjusting {@code headers} to match:
     * {@code Content-Encoding}, {@code Vary} and a weak {@code ETag}.
     *
     * @param acceptEncoding the request's {@code Accept-Encoding} values
     * @param setsCookie     whether the answer sets a cookie
     * @param optedOut       whether the route or handler asked for no compression
     */
    byte[] apply(int status, Map<String, List<String>> headers, byte[] body, List<String> acceptEncoding,
                 boolean setsCookie, boolean optedOut) {
        if (!enabled || optedOut || setsCookie || status == 206 || body.length == 0 || body.length < minSize
            || find(headers, "Content-Encoding") != null) {
            return body;
        }
        String type = find(headers, "Content-Type");
        if (type == null || !types.contains(MediaTypes.essence(type.toLowerCase(Locale.ROOT)))) {
            return body;
        }
        // The answer now depends on Accept-Encoding, whichever way it goes, so caches must key on it.
        vary(headers);
        if (!acceptsGzip(acceptEncoding)) {
            return body;
        }
        byte[] compressed = gzip(body);
        if (compressed.length >= body.length) {
            return body;
        }
        headers.put("Content-Encoding", List.of("gzip"));
        String etagName = name(headers, "ETag");
        if (etagName != null) {
            String etag = headers.get(etagName).getFirst();
            if (!etag.startsWith("W/")) {
                headers.put(etagName, List.of("W/" + etag));
            }
        }
        return compressed;
    }

    /** Whether {@code Accept-Encoding} allows gzip: listed (or {@code *}) without {@code q=0}. */
    static boolean acceptsGzip(List<String> acceptEncoding) {
        Boolean star = null;
        for (String header : acceptEncoding) {
            for (String part : header.split(",")) {
                String[] pieces = part.split(";");
                String coding = pieces[0].strip().toLowerCase(Locale.ROOT);
                boolean allowed = true;
                for (int i = 1; i < pieces.length; i++) {
                    String parameter = pieces[i].strip().toLowerCase(Locale.ROOT);
                    if (parameter.startsWith("q=")) {
                        try {
                            allowed = Double.parseDouble(parameter.substring(2)) > 0;
                        } catch (NumberFormatException e) {
                            allowed = false;
                        }
                    }
                }
                if (coding.equals("gzip") || coding.equals("x-gzip")) {
                    return allowed;
                }
                if (coding.equals("*")) {
                    star = allowed;
                }
            }
        }
        return Boolean.TRUE.equals(star);
    }

    private static byte[] gzip(byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, body.length / 4));
        try (GZIPOutputStream gzip = new GZIPOutputStream(out, 8192)) {
            gzip.write(body);
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't gzip a response body in memory", e);
        }
        return out.toByteArray();
    }

    private static void vary(Map<String, List<String>> headers) {
        String name = name(headers, "Vary");
        if (name == null) {
            headers.put("Vary", List.of("Accept-Encoding"));
            return;
        }
        String vary = headers.get(name).getFirst();
        boolean listed = vary.strip().equals("*") || java.util.Arrays.stream(vary.split(","))
            .anyMatch(v -> v.strip().equalsIgnoreCase("Accept-Encoding"));
        if (!listed) {
            headers.put(name, List.of(vary + ", Accept-Encoding"));
        }
    }

    private static String find(Map<String, List<String>> headers, String wanted) {
        String name = name(headers, wanted);
        return name == null || headers.get(name).isEmpty() ? null : headers.get(name).getFirst();
    }

    private static String name(Map<String, List<String>> headers, String wanted) {
        for (String name : headers.keySet()) {
            if (name.equalsIgnoreCase(wanted)) {
                return name;
            }
        }
        return null;
    }
}
