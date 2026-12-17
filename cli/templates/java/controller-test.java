package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.TestApp;
import org.junit.jupiter.api.Test;

class {{Name}}ControllerTest {

    @Test
    void responds() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            assertEquals(200, app.client().get("/{{path}}").status());
        }
    }
}
