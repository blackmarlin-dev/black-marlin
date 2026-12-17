package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.TestApp;
import java.util.Map;
import org.junit.jupiter.api.Test;

class {{Plural}}ControllerTest {

    @Test
    void createsReadsUpdatesAndDeletes() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var client = app.client();

            var created = client.post("/{{path}}", Map.of("name", "First"));
            assertEquals(201, created.status());
            {{Singular}} row = created.json({{Singular}}.class);

            assertEquals("First", client.get("/{{path}}/" + row.id()).json({{Singular}}.class).name());
            assertEquals(200, client.put("/{{path}}/" + row.id(), Map.of("name", "Renamed")).status());
            assertEquals(204, client.delete("/{{path}}/" + row.id()).status());
            assertEquals(404, client.get("/{{path}}/" + row.id()).status());
        }
    }

    @Test
    void rejectsAMissingName() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            assertEquals(400, app.client().post("/{{path}}", Map.of()).status());
        }
    }
}
