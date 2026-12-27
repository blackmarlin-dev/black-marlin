package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** A failed start from main: Marlin's own errors without the stack trace, bugs with it. */
class StartupFailureTest {

    @Test
    void marlinsOwnErrorsAreExplained() {
        ConfigException config = assertThrowsConfig();
        assertTrue(StartupFailure.explained(config), "a setting that can't be read");
        // Marlin's wrapper around a database error the environment caused.
        IllegalStateException database = marlinThrows(new SQLException("Connection to 127.0.0.1:5432 refused."));
        assertTrue(StartupFailure.explained(database));
    }

    @Test
    void bugsKeepTheirStackTrace() {
        assertFalse(StartupFailure.explained(new NullPointerException("x")), "not Marlin's");
        IllegalStateException app = new IllegalStateException("thrown by the app");
        app.setStackTrace(new StackTraceElement[] {new StackTraceElement("com.example.shelf.Main", "main", "Main.java", 12)});
        assertFalse(StartupFailure.explained(app), "thrown outside Marlin");
        assertFalse(StartupFailure.explained(marlinThrows(new NullPointerException("a bug under Marlin's message"))));
        assertFalse(StartupFailure.explained(marlinThrows(new StackOverflowError())));
    }

    @Test
    void onlyMainIsHandledAndTheAppExitsWith1() throws Exception {
        AtomicInteger code = new AtomicInteger(-1);
        StartupFailure.exit = code::set;
        try {
            Thread test = Thread.currentThread();
            StartupFailure.install(new String[0]);
            assertEquals(test.getThreadGroup(), test.getUncaughtExceptionHandler(), "tests keep their handler");

            Thread main = Thread.ofPlatform().name("main").unstarted(() -> {
                StartupFailure.install(new String[0]);
                throw assertThrowsConfig();
            });
            main.start();
            main.join();
            assertEquals(1, code.get());
        } finally {
            StartupFailure.exit = System::exit;
        }
        assertTrue(StartupFailure.traceRequested(new String[] {"--marlin.startup.trace=true"}));
    }

    private static ConfigException assertThrowsConfig() {
        Config config = Config.load(java.nio.file.Path.of("."), new String[] {"--marlin.server.port=abc"}, Map.of(),
            StartupFailureTest.class.getClassLoader());
        try {
            config.getInt("marlin.server.port", 6275);
        } catch (ConfigException e) {
            return e;
        }
        throw new AssertionError("expected a ConfigException");
    }

    /** An exception as Marlin's code throws it: its first frame is in dev.blackmarlin. */
    private static IllegalStateException marlinThrows(Throwable cause) {
        IllegalStateException e = new IllegalStateException("Can't reach the database. Check marlin.datasource.url.", cause);
        e.setStackTrace(List.of(new StackTraceElement("dev.blackmarlin.data.Db", "connect", "Db.java", 10))
            .toArray(StackTraceElement[]::new));
        return e;
    }
}
