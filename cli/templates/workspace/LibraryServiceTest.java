package {{basePkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

/** Starts {{Name}}Module on its own, as an app that imports it would wire it. */
@MarlinTest({{Name}}Module.class)
class {{Name}}ServiceTest {

    @Test
    void isExported({{Name}}Service service) {
        assertEquals("{{name}}", service.describe());
    }
}
