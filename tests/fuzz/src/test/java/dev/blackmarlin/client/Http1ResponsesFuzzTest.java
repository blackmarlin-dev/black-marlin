package dev.blackmarlin.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fuzzes how Http and the gateway read an answer over HTTP/1.1 (ADR 0066). An answer is either refused with
 * an {@link IOException} or read; a body is never longer than what was sent, and once it has been
 * read, the connection is either given back or closed, exactly once. Any other exception, a hang
 * or an OutOfMemoryError is a finding.
 */
class Http1ResponsesFuzzTest {

    @FuzzTest(maxDuration = "30s")
    void responses(FuzzedDataProvider data) {
        String method = data.consumeBoolean() ? "HEAD" : "GET";
        byte[] bytes = data.consumeRemainingAsBytes();
        AtomicInteger reused = new AtomicInteger();
        AtomicInteger discarded = new AtomicInteger();
        Http1.Buffered in = new Http1.Buffered(null, new ByteArrayInputStream(bytes), 512);
        Http1.Response response;
        try {
            response = Http1.read(in, method, reused::incrementAndGet, discarded::incrementAndGet);
        } catch (IOException refused) {
            return;
        }
        assertTrue(response.status() >= 200 && response.status() <= 999, "status " + response.status());
        byte[] body;
        try {
            body = response.body().readAllBytes();
        } catch (IOException refused) {
            return;
        }
        assertTrue(body.length <= bytes.length, "a body longer than the answer");
        assertEquals(1, reused.get() + discarded.get(), "the connection is given back or closed, once");
        if (method.equals("HEAD")) {
            assertEquals(0, body.length, "a HEAD answer has no body");
        }
    }
}
