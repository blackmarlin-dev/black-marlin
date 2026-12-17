package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

{{testUser}}
@MarlinTest(AppModule.class)
class {{Name}}ControllerTest {

    @Test
    void responds(TestClient client) {
        assertEquals(200, client.get("/{{path}}").status());
    }
}
