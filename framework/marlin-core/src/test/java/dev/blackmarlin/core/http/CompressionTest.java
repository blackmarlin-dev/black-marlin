package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Response gzip (ADR 0052): what Accept-Encoding allows, and the settings. The engines' suite covers the wire. */
class CompressionTest {

    private static Config config(String... args) {
        return Config.load(Path.of("."), args, Map.of(), CompressionTest.class.getClassLoader());
    }

    @Test
    void acceptEncodingIsReadAsTheSpecSays() {
        assertTrue(Compression.acceptsGzip(List.of("gzip")));
        assertTrue(Compression.acceptsGzip(List.of("deflate, GZIP;q=0.5")));
        assertTrue(Compression.acceptsGzip(List.of("br", "x-gzip")));
        assertTrue(Compression.acceptsGzip(List.of("*")));
        assertFalse(Compression.acceptsGzip(List.of()));
        assertFalse(Compression.acceptsGzip(List.of("identity, deflate")));
        assertFalse(Compression.acceptsGzip(List.of("gzip;q=0")));
        assertFalse(Compression.acceptsGzip(List.of("gzip;q=0, *")), "gzip named with q=0 wins over *");
        assertFalse(Compression.acceptsGzip(List.of("*;q=0")));
        assertFalse(Compression.acceptsGzip(List.of("gzip;q=lots")));
    }

    @Test
    void onlyListedTypesAtTheMinimumSizeAreCompressed() {
        Compression compression = Compression.from(config("--marlin.server.compression.enabled=true",
            "--marlin.server.compression.min-size=10B", "--marlin.server.compression.types=text/csv"));
        byte[] csv = "a,b\n".repeat(50).getBytes();
        Map<String, List<String>> headers = new LinkedHashMap<>(Map.of("Content-Type", List.of("text/csv; charset=utf-8")));
        byte[] sent = compression.apply(200, headers, csv, List.of("gzip"), false, false);
        assertTrue(sent.length < csv.length);
        assertEquals(List.of("gzip"), headers.get("Content-Encoding"));

        Map<String, List<String>> json = new LinkedHashMap<>(Map.of("Content-Type", List.of("application/json")));
        assertEquals(csv, compression.apply(200, json, csv, List.of("gzip"), false, false), "not in the configured types");
        assertFalse(json.containsKey("Vary"), "the answer doesn't depend on Accept-Encoding");
        Map<String, List<String>> tiny = new LinkedHashMap<>(Map.of("Content-Type", List.of("text/csv")));
        byte[] small = "a,b".getBytes();
        assertEquals(small, compression.apply(200, tiny, small, List.of("gzip"), false, false), "under min-size");
    }

    @Test
    void aBadMinimumSizeSaysWhatToUse() {
        RuntimeException e = assertThrows(RuntimeException.class, () -> Compression.from(config(
            "--marlin.server.compression.enabled=true", "--marlin.server.compression.min-size=-1")));
        assertTrue(e.getMessage().contains("marlin.server.compression.min-size") && e.getMessage().contains("512KB"), e.getMessage());
    }
}
