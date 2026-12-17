package dev.blackmarlin.testing;

import dev.blackmarlin.core.json.Json;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A response received by {@link TestClient}. */
public record TestResponse(int status, String body, Map<String, List<String>> headers) {

    /** The body parsed as JSON into a type. */
    public <T> T json(Class<T> type) {
        return Json.read(body, type);
    }

    /** The body parsed as JSON into maps, lists and values. */
    public Object json() {
        return Json.parse(body);
    }

    public Optional<String> header(String name) {
        return headers.entrySet().stream()
            .filter(e -> e.getKey().equalsIgnoreCase(name))
            .flatMap(e -> e.getValue().stream())
            .findFirst();
    }
}
