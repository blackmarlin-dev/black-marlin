package dev.blackmarlin.openapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.openapi.app.ReportsModule;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpecBuilderTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> responses(Map<String, Object> spec, String path) {
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        Map<String, Object> get = (Map<String, Object>) ((Map<String, Object>) paths.get(path)).get("get");
        return (Map<String, Object>) get.get("responses");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aDownloadIsABinaryBodyWithPartialAndNotModifiedResponses() {
        Map<String, Object> spec = (Map<String, Object>) Json.parse(SpecBuilder.build(Marlin.create(ReportsModule.class)));

        Map<String, Object> file = responses(spec, "/reports/latest.pdf");
        Map<String, Object> ok = (Map<String, Object>) file.get("200");
        assertEquals(Map.of("application/octet-stream", Map.of("schema", Map.of("type", "string", "format", "binary"))), ok.get("content"));
        assertEquals("Part of the file, for a Range request", ((Map<String, Object>) file.get("206")).get("description"));
        assertEquals(true, file.containsKey("304"));

        Map<String, Object> json = responses(spec, "/reports/latest");
        Map<String, Object> content = (Map<String, Object>) ((Map<String, Object>) json.get("200")).get("content");
        assertEquals(true, content.containsKey("application/json"));
        assertFalse(json.containsKey("206"));
    }
}
