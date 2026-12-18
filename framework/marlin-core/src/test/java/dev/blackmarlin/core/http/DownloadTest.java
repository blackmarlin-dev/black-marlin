package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Downloads: streamed bodies, ranges, conditional requests and file names, plus body limits. */
class DownloadTest {

    @TempDir
    Path dir;

    private static final String TEXT = "0123456789abcdefghij";

    private Path file() throws IOException {
        Path file = dir.resolve("report.txt");
        Files.writeString(file, TEXT);
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-02T03:04:05Z")));
        return file;
    }

    private static HttpPipeline pipeline(Handler handler, String... args) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/file", List.of(), handler, "test", false));
        router.add(new Route(HttpMethod.HEAD, "/file", List.of(), handler, "test", false));
        router.add(new Route(HttpMethod.POST, "/echo", List.of(), ctx -> ctx.text(new String(ctx.bodyBytes(), StandardCharsets.UTF_8)), "test", false));
        router.add(new Route(HttpMethod.POST, "/twice", List.of(), ctx -> {
            ctx.bodyStream();
            ctx.bodyStream();
        }, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), args, Map.of(), DownloadTest.class.getClassLoader());
        return new HttpPipeline(router, List.of(), null, config, false);
    }

    private static FakeExchange send(HttpPipeline pipeline, String method, String path, Map<String, String> headers, String body) {
        FakeExchange exchange = new FakeExchange(method, path, headers, body);
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static FakeExchange get(HttpPipeline pipeline, String... headers) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < headers.length; i += 2) {
            map.put(headers[i], headers[i + 1]);
        }
        return send(pipeline, "GET", "/file", map, "");
    }

    @Test
    void aFileIsSentWholeWithItsTypeValidatorsAndRangeSupport() throws IOException {
        Path file = file();
        FakeExchange response = get(pipeline(ctx -> ctx.download(Download.file(file))));

        assertEquals(200, response.status);
        assertEquals(TEXT, response.bodyText());
        assertEquals("text/plain; charset=utf-8", response.headers.get("Content-Type"));
        assertEquals("bytes", response.headers.get("Accept-Ranges"));
        assertEquals("Fri, 2 Jan 2026 03:04:05 GMT", response.headers.get("Last-Modified"));
        assertTrue(response.headers.get("ETag").startsWith("\"14-"), response.headers.get("ETag"));
    }

    @Test
    void aRangeIsAnsweredWithPartialContent() throws IOException {
        Path file = file();
        HttpPipeline pipeline = pipeline(ctx -> ctx.download(Download.file(file)));

        FakeExchange middle = get(pipeline, "Range", "bytes=5-9");
        assertEquals(206, middle.status);
        assertEquals("56789", middle.bodyText());
        assertEquals("bytes 5-9/20", middle.headers.get("Content-Range"));

        FakeExchange open = get(pipeline, "Range", "bytes=15-");
        assertEquals("fghij", open.bodyText());
        FakeExchange suffix = get(pipeline, "Range", "bytes=-3");
        assertEquals("hij", suffix.bodyText());
        FakeExchange pastTheEnd = get(pipeline, "Range", "bytes=18-99");
        assertEquals("ij", pastTheEnd.bodyText(), "a range past the end is cut to the end");
    }

    @Test
    void anUnsatisfiableRangeIs416AndOddRangesAreIgnored() throws IOException {
        Path file = file();
        HttpPipeline pipeline = pipeline(ctx -> ctx.download(Download.file(file)));

        FakeExchange beyond = get(pipeline, "Range", "bytes=20-");
        assertEquals(416, beyond.status);
        assertEquals("bytes */20", beyond.headers.get("Content-Range"));

        assertEquals(200, get(pipeline, "Range", "bytes=0-1,5-6").status, "several ranges: the whole file");
        assertEquals(200, get(pipeline, "Range", "items=0-1").status, "not bytes: the whole file");
        assertEquals(200, get(pipeline, "Range", "bytes=9-2").status, "malformed: the whole file");
    }

    @Test
    void conditionalRequestsGet304() throws IOException {
        Path file = file();
        HttpPipeline pipeline = pipeline(ctx -> ctx.download(Download.file(file)));
        String etag = get(pipeline).headers.get("ETag");

        FakeExchange byTag = get(pipeline, "If-None-Match", "\"other\", " + etag);
        assertEquals(304, byTag.status);
        assertEquals(0, byTag.responseBody.length);
        assertEquals(304, get(pipeline, "If-None-Match", "*").status);
        assertEquals(200, get(pipeline, "If-None-Match", "\"other\"").status);

        assertEquals(304, get(pipeline, "If-Modified-Since", "Fri, 2 Jan 2026 03:04:05 GMT").status);
        assertEquals(200, get(pipeline, "If-Modified-Since", "Thu, 1 Jan 2026 00:00:00 GMT").status);
    }

    @Test
    void ifRangeSendsTheWholeFileWhenTheClientsCopyIsStale() throws IOException {
        Path file = file();
        HttpPipeline pipeline = pipeline(ctx -> ctx.download(Download.file(file)));
        String etag = get(pipeline).headers.get("ETag");

        assertEquals(206, get(pipeline, "Range", "bytes=0-1", "If-Range", etag).status);
        FakeExchange stale = get(pipeline, "Range", "bytes=0-1", "If-Range", "\"old\"");
        assertEquals(200, stale.status);
        assertEquals(TEXT, stale.bodyText());
        assertEquals(206, get(pipeline, "Range", "bytes=0-1", "If-Range", "Fri, 2 Jan 2026 03:04:05 GMT").status);
    }

    @Test
    void aHeadRequestGetsTheHeadersWithoutTheBody() throws IOException {
        Path file = file();
        FakeExchange head = send(pipeline(ctx -> ctx.download(Download.file(file))), "HEAD", "/file", Map.of(), "");

        assertEquals(200, head.status);
        assertEquals(0, head.responseBody.length);
        assertEquals("bytes", head.headers.get("Accept-Ranges"));
    }

    @Test
    void aFileNameIsSafeForTheHeaderAndKeepsItsUnicode() {
        FakeExchange response = get(pipeline(ctx -> ctx.download(
            Download.bytes(new byte[] {1, 2}, "application/pdf").filename("Résumé \"final\".pdf"))));

        assertEquals("attachment; filename=\"R_sum_ _final_.pdf\"; filename*=UTF-8''R%C3%A9sum%C3%A9%20%22final%22.pdf",
            response.headers.get("Content-Disposition"));
        assertArrayEquals(new byte[] {1, 2}, response.responseBody);

        FakeExchange inline = get(pipeline(ctx -> ctx.download(Download.bytes(new byte[0], "image/png").inline())));
        assertEquals("inline", inline.headers.get("Content-Disposition"));
    }

    @Test
    void aStreamOfUnknownSizeIsWrittenAsItGoesWithoutRanges() {
        FakeExchange response = get(pipeline(ctx -> ctx.download(
            Download.stream("text/csv", -1, out -> out.write("a,b\n1,2\n".getBytes(StandardCharsets.UTF_8)))
                .cacheControl("no-store"))), "Range", "bytes=0-1");

        assertEquals(200, response.status, "a stream can't seek, so the range is ignored");
        assertEquals("a,b\n1,2\n", response.bodyText());
        assertEquals("no-store", response.headers.get("Cache-Control"));
        assertNull(response.headers.get("Accept-Ranges"));
    }

    @Test
    void bodiesOverTheLimitAre413NamingTheSetting() {
        HttpPipeline pipeline = pipeline(ctx -> { }, "--marlin.server.max-body-size=8B");

        FakeExchange declared = send(pipeline, "POST", "/echo", Map.of("Content-Length", "9"), "123456789");
        assertEquals(413, declared.status);
        assertTrue(declared.bodyText().contains("larger than 8B. Send a smaller one, or raise marlin.server.max-body-size."),
            declared.bodyText());

        FakeExchange undeclared = send(pipeline, "POST", "/echo", Map.of(), "123456789");
        assertEquals(413, undeclared.status, "a body without Content-Length is counted as it's read");

        FakeExchange fits = send(pipeline, "POST", "/echo", Map.of(), "12345678");
        assertEquals(200, fits.status);
        assertEquals("12345678", fits.bodyText());
    }

    @Test
    void aStreamedBodyCanBeReadOnlyOnce() {
        FakeExchange response = send(pipeline(ctx -> { }), "POST", "/twice", Map.of(), "x");
        assertEquals(500, response.status);
        assertFalse(response.bodyText().contains("Exception"), response.bodyText());
    }

    @Test
    void contentTypesComeFromFileNames() {
        assertEquals("image/png", MediaTypes.forFilename("photos/Cat.PNG"));
        assertEquals("application/pdf", MediaTypes.forFilename("a.b.pdf"));
        assertEquals("application/octet-stream", MediaTypes.forFilename("Makefile"));
        assertEquals("image/svg+xml", MediaTypes.essence("image/svg+xml; charset=utf-8"));
    }
}
