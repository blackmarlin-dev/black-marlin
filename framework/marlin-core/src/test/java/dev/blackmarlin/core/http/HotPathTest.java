package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
