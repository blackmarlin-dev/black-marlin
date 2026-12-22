package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.spi.Refusals;
import dev.blackmarlin.core.spi.ServerLimits;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** What Marlin refuses in a request's path, length and body before a handler sees it (ADR 0044). */
class RequestInputTest {

    @Test
    void pathsAreDecodedOnce() throws Exception {
        assertEquals("/users/ada lovelace", PathDecoder.decode("/users/ada%20lovelace"));
        assertEquals("/files/%2F", PathDecoder.decode("/files/%252F"), "%25 decodes to %, and only once");
        assertEquals("/files/100%", PathDecoder.decode("/files/100%25"));
        assertEquals("/a+b", PathDecoder.decode("/a+b"), "+ is a plus in a path, not a space");
        assertEquals("/café", PathDecoder.decode("/caf%C3%A9"));
        assertEquals("/a/b", PathDecoder.decode("//a///b/"));
        assertEquals("/", PathDecoder.decode(""));
    }

    @Test
    void pathsThatCanPassForOthersAreRefusedWithTheReason() {
        assertRefused("/caf%C3%28", "valid UTF-8");
        assertRefused("/a%zz", "malformed escape");
        assertRefused("/a%2", "malformed escape");
        assertRefused("/a%00", "NUL");
        assertRefused("/..%2Fetc", "slash (%2F)");
        assertRefused("/..%5Cwin", "backslash (%5C)");
        assertRefused("/a\\b", "backslash");
        assertRefused("/files/%2e%2e", "'..' segment");
        assertRefused("/files/../etc", "'..' segment");
        assertRefused("/./x", "'.' segment");
        assertRefused("/caf\u00e9", "U+00E9");
        assertRefused("/a b", "a space");
        assertRefused("/a\u0001", "control character 0x01");
    }

    private static void assertRefused(String raw, String reason) {
        var e = assertThrows(PathDecoder.BadPath.class, () -> PathDecoder.decode(raw), raw);
        assertTrue(e.getMessage().contains(reason), raw + ": " + e.getMessage());
    }

    @Test
    void contentLengthIsDigitsOnly() {
        assertEquals(42, DefaultContext.contentLength("42"));
        assertEquals(0, DefaultContext.contentLength(" 0 "));
        for (String bad : new String[] {"+3", "-1", "3, 5", "0x10", "", "99999999999999999999", "1e3"}) {
            var e = assertThrows(HttpStatusException.class, () -> DefaultContext.contentLength(bad), bad);
            assertEquals(400, e.status());
        }
    }

    @Test
    void aMalformedEscapeInAQueryOrFormIsTheClientsError() {
        var e = assertThrows(HttpStatusException.class, () -> DefaultContext.formDecode("a%zz", "query string"));
        assertEquals(400, e.status());
        assertTrue(e.getMessage().contains("query string"));
    }

    @Test
    void aBodyThatStopsArrivingEndsWith408AndLeavesTheThreadUninterrupted() throws Exception {
        ReadWatch watch = new ReadWatch(Duration.ofMillis(200));
        PipedOutputStream client = new PipedOutputStream();
        PipedInputStream socket = new PipedInputStream(client);
        client.write("abc".getBytes());
        LimitedInputStream body = new LimitedInputStream(socket, 1024, "marlin.server.max-body-size", watch);
        byte[] buffer = new byte[16];
        assertEquals(3, body.read(buffer));
        long start = System.nanoTime();
        var e = assertThrows(HttpStatusException.class, () -> body.read(buffer));
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertEquals(408, e.status());
        assertTrue(e.getMessage().contains("marlin.server.read-timeout"), e.getMessage());
        assertTrue(millis >= 150 && millis < 3000, "ended near the timeout, after " + millis + "ms");
        assertFalse(Thread.currentThread().isInterrupted(), "the interrupt doesn't reach the handler's later code");
        body.release();
    }

    @Test
    void aBodyThatKeepsArrivingIsntCutOff() throws Exception {
        ReadWatch watch = new ReadWatch(Duration.ofMillis(300));
        PipedOutputStream client = new PipedOutputStream();
        PipedInputStream socket = new PipedInputStream(client);
        Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 8; i++) {
                    client.write('x');
                    client.flush();
                    Thread.sleep(100);
                }
                client.close();
            } catch (IOException | InterruptedException ignored) {
                // The test failed elsewhere.
            }
        });
        try (LimitedInputStream body = new LimitedInputStream(socket, 1024, "marlin.server.max-body-size", watch)) {
            assertEquals(8, body.readAllBytes().length, "800ms of body, never 300ms without a byte");
        }
    }

    @Test
    void readErrorsFromTheEngineAre400() {
        LimitedInputStream body = new LimitedInputStream(new java.io.InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("Bad chunk header");
            }
        }, 1024, "marlin.server.max-body-size");
        var e = assertThrows(HttpStatusException.class, body::read);
        assertEquals(400, e.status());
        assertTrue(e.getMessage().contains("Bad chunk header"));
    }

    @Test
    void serverLimitsNameTheSettingWhenTheyreWrong() {
        assertEquals(8192, ServerLimits.DEFAULTS.maxHeaderSize());
        var e = assertThrows(IllegalArgumentException.class,
            () -> new ServerLimits(0, 8192, Duration.ofSeconds(1), Duration.ofSeconds(1), 1));
        assertTrue(e.getMessage().contains("marlin.server.max-request-line"), e.getMessage());
        var timeout = assertThrows(IllegalArgumentException.class,
            () -> new ServerLimits(1, 1, Duration.ZERO, Duration.ofSeconds(1), 1));
        assertTrue(timeout.getMessage().contains("marlin.server.header-timeout"), timeout.getMessage());
        assertEquals("30s", Refusals.format(Duration.ofSeconds(30)));
        assertEquals("2m", Refusals.format(Duration.ofMinutes(2)));
        assertEquals("250ms", Refusals.format(Duration.ofMillis(250)));
    }
}
