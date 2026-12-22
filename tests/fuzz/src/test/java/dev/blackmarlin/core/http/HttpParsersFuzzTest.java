package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Fuzzes the parsers Marlin runs on request input above the engine (ADR 0044). Each test states
 * what may come out: a refusal the client caused (a {@link HttpStatusException} 4xx) or a result
 * with the property below. Any other exception, a hang or an OutOfMemoryError is a finding.
 *
 * <p>{@code ./gradlew build} replays the inputs saved under src/test/resources; scripts/fuzz.sh
 * runs Jazzer on one test at a time and saves new crashes there.
 */
class HttpParsersFuzzTest {

    private static final Path UPLOADS;
    private static final Multipart.Limits LIMITS;

    static {
        try {
            UPLOADS = Files.createTempDirectory("marlin-fuzz-uploads");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // Small, so inputs reach every limit and files go to disk past 1KB.
        LIMITS = new Multipart.Limits(64 * 1024, 16 * 1024, 20, 1024, UPLOADS);
    }

    @FuzzTest(maxDuration = "30s")
    void paths(FuzzedDataProvider data) {
        String raw = data.consumeRemainingAsString();
        String path;
        try {
            path = PathDecoder.decode(raw);
        } catch (PathDecoder.BadPath refused) {
            assertNotNull(refused.getMessage());
            return;
        }
        assertTrue(path.startsWith("/"), path);
        assertFalse(path.contains("//"), path);
        assertFalse(path.indexOf('\0') >= 0 || path.indexOf('\\') >= 0, path);
        for (String segment : path.substring(1).split("/")) {
            assertFalse(segment.equals(".") || segment.equals(".."), "a dot segment got through: " + path);
        }
    }

    @FuzzTest(maxDuration = "30s")
    void ranges(FuzzedDataProvider data) {
        long length = data.consumeLong(0, Long.MAX_VALUE / 2);
        String header = data.consumeRemainingAsString();
        long[] span = DefaultContext.range(header, length);
        if (span == null || span.length == 0) {
            return; // ignored, or 416
        }
        assertTrue(span[0] >= 0 && span[0] <= span[1] && span[1] < length,
            "Range '" + header + "' on " + length + " bytes gave " + Arrays.toString(span));
    }

    @FuzzTest(maxDuration = "30s")
    void multipart(FuzzedDataProvider data) throws IOException {
        String contentType = data.consumeBoolean() ? "multipart/form-data; boundary=XyZ" : data.consumeString(200);
        byte[] body = data.consumeRemainingAsBytes();
        List<Path> temporary = new ArrayList<>();
        try {
            String boundary = Multipart.boundary(contentType);
            FormData form = Multipart.parse(new ByteArrayInputStream(body), boundary, FormSpec.ANY, LIMITS, temporary);
            assertNotNull(form);
        } catch (HttpStatusException refused) {
            assertTrue(refused.status() == 400 || refused.status() == 413, refused.status() + ": " + refused.getMessage());
        } finally {
            for (Path file : temporary) {
                Files.deleteIfExists(file);
            }
        }
        try (Stream<Path> left = Files.list(UPLOADS)) {
            assertEquals(List.of(), left.toList(), "temporary files the request didn't list for deletion");
        }
    }

    @FuzzTest(maxDuration = "30s")
    void queries(String raw) {
        try {
            DefaultContext.parseQuery(raw);
        } catch (HttpStatusException refused) {
            assertEquals(400, refused.status(), refused.getMessage());
        }
    }

    @FuzzTest(maxDuration = "30s")
    void cookies(FuzzedDataProvider data) {
        String name = data.consumeString(20);
        String header = data.consumeRemainingAsString();
        Optional<String> value = DefaultContext.cookie(List.of(header), name);
        value.ifPresent(v -> assertFalse(v.contains(";"), "a cookie value ran into the next cookie: " + v));
    }

    @FuzzTest(maxDuration = "30s")
    void mediaTypes(FuzzedDataProvider data) {
        String contentType = data.consumeString(200);
        String pattern = data.consumeString(100);
        String filename = data.consumeString(100);
        byte[] head = data.consumeRemainingAsBytes();
        MediaTypes.essence(contentType);
        MediaTypes.matches(contentType, pattern);
        MediaTypes.forFilename(filename);
        assertNotNull(MediaTypes.detect(head, filename));
    }

    private static final TrustedProxies PROXIES = TrustedProxies.of(List.of("10.0.0.0/8", "::1", "192.168.1.7"));

    @FuzzTest(maxDuration = "30s")
    void forwardedFor(FuzzedDataProvider data) {
        String remote = data.consumeBoolean() ? "10.1.2.3" : data.consumeString(60);
        List<String> headers = new ArrayList<>();
        while (data.remainingBytes() > 0 && headers.size() < 4) {
            headers.add(data.consumeString(200));
        }
        String client = PROXIES.clientAddress(remote, headers);
        boolean fromHeader = headers.stream().flatMap(h -> Arrays.stream(h.split(","))).map(String::strip).anyMatch(client::equals);
        assertTrue(client.equals(remote) || fromHeader, "client address '" + client + "' came from nowhere");
    }
}
