package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Data section's catalog: one per jar, served as one. */
class DataFeatureTest {

    @Test
    void catalogsFromSeveralJarsAreServedAsOne(@TempDir Path dir) throws IOException {
        Path app = write(dir.resolve("app"), """
            {"version": 1, "schema": {"postgres": "17.2", "migrations": ["V1__orders.sql"], "tables": ["orders"]},
             "entities": [{"name": "Order"}], "repositories": [{"name": "Orders"}]}
            """);
        Path library = write(dir.resolve("library"), """
            {"version": 1, "schema": null, "entities": [{"name": "AuditEntry"}], "repositories": [{"name": "AuditEntries"}]}
            """);
        try (URLClassLoader loader = new URLClassLoader(new URL[] {library.toUri().toURL(), app.toUri().toURL()}, null)) {
            Map<String, Object> catalog = DataFeature.catalog(loader);
            assertEquals(List.of("AuditEntry", "Order"), names(catalog.get("entities")));
            assertEquals(List.of("AuditEntries", "Orders"), names(catalog.get("repositories")));
            assertEquals("17.2", ((Map<?, ?>) catalog.get("schema")).get("postgres"), "the one jar with a snapshot");
        }
    }

    @Test
    void withoutCatalogsTheListsAreEmpty(@TempDir Path dir) throws IOException {
        try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
            Map<String, Object> catalog = DataFeature.catalog(loader);
            assertEquals(List.of(), catalog.get("entities"));
            assertEquals(List.of(), catalog.get("repositories"));
        }
    }

    private static List<Object> names(Object list) {
        return ((List<?>) list).stream().<Object>map(m -> ((Map<?, ?>) m).get("name")).toList();
    }

    private static Path write(Path root, String json) throws IOException {
        Path file = root.resolve(DataFeature.CATALOG);
        Files.createDirectories(file.getParent());
        Files.writeString(file, json);
        return root;
    }
}
