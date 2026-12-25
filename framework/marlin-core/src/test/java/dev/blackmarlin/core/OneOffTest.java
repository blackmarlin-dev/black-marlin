package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code --marlin.run=<name>}: a command runs and its code is the exit code (ADR 0060). */
class OneOffTest {

    private final List<Integer> exits = new ArrayList<>();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private IntConsumer exit;
    private PrintStream stderr;

    @BeforeEach
    void capture() {
        exit = OneOff.exit;
        stderr = System.err;
        OneOff.exit = exits::add;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restore() {
        OneOff.exit = exit;
        System.setErr(stderr);
    }

    private static Map<String, OneOff.Registered> commands(MarlinApp.Command seed) {
        Map<String, OneOff.Registered> commands = new LinkedHashMap<>();
        commands.put("seed", new OneOff.Registered("fills the database with made-up rows", seed));
        return commands;
    }

    @Test
    void theCommandsCodeIsTheExitCode() {
        OneOff.run("seed", commands(() -> 0));
        OneOff.run("seed", commands(() -> 3));
        assertEquals(List.of(0, 3), exits);
    }

    @Test
    void aFailingCommandExitsWithOneAndSaysWhy() {
        OneOff.run("seed", commands(() -> {
            throw new IllegalStateException("no database");
        }));
        assertEquals(List.of(1), exits);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("seed failed: no database"), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void anUnknownNameListsTheCommandsAndExitsWithTwo() {
        OneOff.run("sed", commands(() -> 0));
        assertEquals(List.of(2), exits);
        String said = err.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains("No command 'sed'") && said.contains("seed  fills the database"), said);
    }

    @Test
    void twoCommandsWithOneNameAreRefused() {
        MarlinApp app = new MarlinApp(dev.blackmarlin.core.config.Config.load(new String[0]));
        app.command("seed", "one", () -> 0);
        IllegalStateException twice = assertThrows(IllegalStateException.class, () -> app.command("seed", "two", () -> 0));
        assertTrue(twice.getMessage().contains("Keep one of them"), twice.getMessage());
    }
}
