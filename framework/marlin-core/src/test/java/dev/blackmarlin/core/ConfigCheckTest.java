package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** --marlin.config.check=true: everything up to the port, then an exit code instead of a server. */
class ConfigCheckTest {

    private final List<Integer> exits = new ArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream stdout;
    private PrintStream stderr;

    @BeforeEach
    void capture() {
        ConfigCheck.exit = exits::add;
        stdout = System.out;
        stderr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restore() {
        ConfigCheck.exit = System::exit;
        System.setOut(stdout);
        System.setErr(stderr);
    }

    @Test
    void aCheckStopsBeforeTheServerAndReportsSecrets(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("secrets"));
        Files.writeString(dir.resolve("secrets/payments.api-key"), "sk_live_1\n");
        Config config = Config.load(dir, new String[] {"--marlin.config.check=true", "--marlin.secrets.dirs=secrets",
            "--marlin.server.port=1"}, Map.of(), getClass().getClassLoader());
        MarlinApp app = new MarlinApp(config);
        app.beforeListen("migrations", () -> {
            throw new AssertionError("a check runs no startup tasks");
        });

        assertNull(app.listen(), "no server");
        assertEquals(List.of(0), exits);
        String report = out.toString(StandardCharsets.UTF_8);
        assertTrue(report.startsWith("Config check passed for the base config."), report);
        assertTrue(report.contains("  Secrets: 1 key from secret file " + dir.resolve("secrets").resolve("payments.api-key")),
            report);
        assertTrue(!report.contains("sk_live_1"), "values are never shown");
        assertTrue(report.endsWith("Nothing was started: no migrations, no onStart, no port.\n"), report);
    }

    @Test
    void aConfigThatWouldStopStartupExitsOne() {
        assertThrows(RuntimeException.class,
            () -> Marlin.create(Object.class, "--marlin.config.check=true", "--profile=no-such-profile"));
        assertEquals(List.of(1), exits);
        String message = err.toString(StandardCharsets.UTF_8);
        assertTrue(message.startsWith("Config check failed: startup would stop with:\n  "), message);
        assertTrue(message.contains("no-such-profile"), message);
    }
}
