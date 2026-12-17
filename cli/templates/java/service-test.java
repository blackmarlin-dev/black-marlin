package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

class {{Name}}ServiceTest {

    @Test
    void creates() {
        assertNotNull(new {{Name}}Service());
    }
}
