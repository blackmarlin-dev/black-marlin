package {{basePkg}}.hello;

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.TestApp;
import org.junit.jupiter.api.Test;

class HelloControllerTest {

    @Test
    void greets() {
        try (TestApp app = TestApp.start(AppModule.class)) {
            var response = app.client().get("/hello?name=Marlin");
            assertEquals(200, response.status());
            assertEquals("Hello, Marlin!", response.json(HelloController.Greeting.class).message());
        }
    }
}
