package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The build reads createQueryBuilder strings with a copy of marlin-data's tokenizer, so both give
 * the same messages. This fails when the copies drift apart.
 */
class QueryTokensCopyTest {

    @Test
    void theProcessorsCopyMatchesMarlinData() throws IOException {
        Path data = Path.of("../marlin-data/src/main/java/dev/blackmarlin/data/QueryTokens.java");
        Path copy = Path.of("src/main/java/dev/blackmarlin/processor/QueryTokens.java");
        String expected = Files.readString(data)
            .replaceFirst("package dev.blackmarlin.data;", "package dev.blackmarlin.processor;");
        assertEquals(expected, Files.readString(copy), "QueryTokens.java differs between marlin-data and"
            + " marlin-processor. Change marlin-data's, then copy it over the processor's, changing only its package"
            + " line.");
    }
}
