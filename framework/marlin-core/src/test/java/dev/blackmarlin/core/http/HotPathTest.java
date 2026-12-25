package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Hot-path shortcuts give the same results as the code they replaced (ADR 0046). */
class HotPathTest {

    @Test
    void bodiesReadWholeLikeReadAllBytes() throws IOException {
        for (int size : new int[] {0, 1, 100, 1023, 1024, 1025, 5000, 70_000}) {
            byte[] body = new byte[size];
            for (int i = 0; i < size; i++) {
                body[i] = (byte) (i * 31);
            }
            // Read a few bytes at a time, as a socket gives them.
            assertArrayEquals(body, DefaultContext.readAll(trickle(body), size), "declared " + size);
            assertArrayEquals(body, DefaultContext.readAll(trickle(body), -1), "undeclared " + size);
            // A gzipped body declares fewer bytes than it unpacks to; a short one ends early.
            assertArrayEquals(body, DefaultContext.readAll(trickle(body), size / 2), "more than declared " + size);
            assertArrayEquals(body, DefaultContext.readAll(trickle(body), size + 10L), "less than declared " + size);
        }
    }

    private static InputStream trickle(byte[] body) {
        return new FilterInputStream(new ByteArrayInputStream(body)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(len, 7));
            }
        };
    }

    @Test
    void requestIdsAreEightHexDigitsLikeStringFormat() {
        for (int value : new int[] {0, 1, 0xf, 0x10, 0xabc, 0x7fffffff, -1, Integer.MIN_VALUE, 0x00ff00ff, 123456789}) {
            assertEquals(String.format("%08x", value), DefaultContext.hex8(value));
        }
    }

    @Test
    void etagsAreTheFirst128BitsOfTheBodysSha256() {
        // Computed outside Java: base64url(sha256(body)[0:16]), unpadded.
        assertEquals("\"kIZJH6ByYfLjUe6ESzcV8g\"", ETags.of("hello marlin".getBytes(StandardCharsets.UTF_8)));
        assertEquals("\"47DEQpj8HBSa-_TImW-5JA\"", ETags.of(new byte[0]));
    }

    @Test
    void etagsAreRightFromManyThreadsAtOnce() throws Exception {
        byte[] body = "hello marlin".getBytes(StandardCharsets.UTF_8);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<String>> tags = new ArrayList<>();
            for (int i = 0; i < 2_000; i++) {
                tags.add(pool.submit(() -> ETags.of(body)));
            }
            for (Future<String> tag : tags) {
                assertEquals("\"kIZJH6ByYfLjUe6ESzcV8g\"", tag.get());
            }
        }
    }
}
