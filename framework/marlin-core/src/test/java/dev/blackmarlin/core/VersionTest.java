package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The version apps show (the banner, the Dev UI, the ops view) is the one the build publishes. */
class VersionTest {

    @Test
    void theVersionConstantsMatchGradleProperties() throws Exception {
        // Tests run in framework/marlin-core.
        String properties = Files.readString(Path.of("../../gradle.properties"));
        Matcher version = Pattern.compile("(?m)^version=(.+)$").matcher(properties);
        version.find();
        String published = version.group(1).strip();
        assertEquals(published, Marlin.VERSION, "Set Marlin.VERSION to gradle.properties' version");
        String processor = Files.readString(Path.of("../marlin-processor/src/main/java/dev/blackmarlin/processor/MarlinProcessor.java"));
        Matcher constant = Pattern.compile("static final String VERSION = \"([^\"]+)\"").matcher(processor);
        constant.find();
        assertEquals(published, constant.group(1), "Set MarlinProcessor.VERSION to gradle.properties' version");
    }
}
