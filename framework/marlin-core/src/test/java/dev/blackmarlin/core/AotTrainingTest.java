package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import dev.blackmarlin.core.config.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * --marlin.aot.train=true (ADR 0046, phase 3): training that can't wire still exits 0. The run
 * itself, which needs an engine, is in the engine contract tests.
 */
class AotTrainingTest {

    private final List<Integer> exits = new ArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private PrintStream stdout;

    @BeforeEach
    void capture() {
        AotTraining.exit = exits::add;
        stdout = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restore() {
        AotTraining.exit = System::exit;
        System.setOut(stdout);
    }

    @Test
    void trainingThatCantWireStillExitsZero() {
        assertThrows(RuntimeException.class,
            () -> Marlin.create(Object.class, "--marlin.aot.train=true", "--profile=no-such-profile"));
        assertEquals(List.of(0), exits);
        String report = out.toString(StandardCharsets.UTF_8);
        assertTrue(report.startsWith("AOT training couldn't start the app, so it trains on the framework alone: "), report);
        assertTrue(report.contains("no-such-profile"), report);
        // Core's tests have no engine, so the bare app stops too; still 0.
        assertTrue(report.contains("AOT training stopped early, so the cache holds what loaded until then: No HTTP engine"), report);
    }

    @Test
    void unsetPlaceholdersReadAsEmptyInTraining(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), "app:\n  api-key-hash: ${AOT_TEST_UNSET_HASH}\n");
        Config config = Config.load(dir, new String[] {"--marlin.aot.train=true"}, Map.of(), getClass().getClassLoader());
        assertTrue(config.lookupSource("app.api-key-hash").isPresent(), "the key loaded");
        assertEquals(java.util.Optional.empty(), config.get("app.api-key-hash"), "empty reads as not set");
        assertThrows(RuntimeException.class, () -> Config.load(dir, new String[0], Map.of(), getClass().getClassLoader()),
            "outside training it still stops startup");
    }

    @Test
    void onlyTheFlagStartsTraining() {
        assertTrue(AotTraining.requested(new String[] {"--marlin.aot.train=true"}));
        assertFalse(AotTraining.requested(new String[] {"--marlin.aot.train=false", "--marlin.config.check=true"}));
    }
}
