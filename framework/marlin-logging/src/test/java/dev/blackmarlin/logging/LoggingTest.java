package dev.blackmarlin.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.log.RequestLog;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.ServiceLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The three logging APIs all reach the console renderer. */
class LoggingTest {

    private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
    private PrintStream original;

    @BeforeEach
    void captureStandardOutput() {
        original = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        Logging.configure(new LogSettings(Level.INFO, Map.of(), false, true, false, "com.example"));
    }

    @AfterEach
    void restore() {
        System.setOut(original);
        Logging.configure(LogSettings.fromEnvironment());
    }

    private String output() {
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    void jsonFormatWritesOneObjectPerLine() {
        Logging.configure(new LogSettings(Level.INFO, Map.of(), false, true, false, "com.example", true));
        LoggerFactory.getLogger("com.example.orders.OrdersService").atInfo()
            .addKeyValue("orderId", 7).log("Placed order");
        String line = output();
        assertTrue(line.startsWith("{\"time\":\""), line);
        assertTrue(line.contains("\"level\":\"INFO\",\"logger\":\"com.example.orders.OrdersService\",\"thread\":\""), line);
        assertTrue(line.endsWith("\"message\":\"Placed order\",\"orderId\":7}\n"), line);
    }

    @Test
    void auditEventsAreJsonFields() {
        Logging.configure(new LogSettings(Level.INFO, Map.of(), false, true, false, "com.example", true));
        new dev.blackmarlin.core.audit.Audit(java.util.List.of(), true, java.time.Clock.systemUTC())
            .record("account.sign-in", dev.blackmarlin.core.audit.AuditEvent.Outcome.FAILURE, "acc-1",
                Map.of("reason", "wrong-password"));
        String line = output();
        assertTrue(line.contains("\"level\":\"WARN\",\"logger\":\"dev.blackmarlin.audit\""), line);
        assertTrue(line.contains("\"message\":\"account.sign-in failure\",\"action\":\"account.sign-in\",\"outcome\":\"failure\","
            + "\"target\":\"acc-1\",\"reason\":\"wrong-password\"}"), line);
    }

    @Test
    void anAuditLineOnTheConsoleDoesntRepeatItsActionAndOutcome() {
        new dev.blackmarlin.core.audit.Audit(java.util.List.of(), true, java.time.Clock.systemUTC())
            .record("account.sign-in", dev.blackmarlin.core.audit.AuditEvent.Outcome.FAILURE, "acc-1",
                Map.of("reason", "wrong-password"));
        String line = output();
        assertTrue(line.contains("account.sign-in failure  target=acc-1 reason=wrong-password\n"), line);
        assertTrue(!line.contains("action=") && !line.contains("outcome="), line);
    }

    @Test
    void slf4jUsesMarlin() {
        Logger log = LoggerFactory.getLogger("com.example.orders.OrdersService");
        assertInstanceOf(MarlinServiceProvider.Slf4jLogger.class, log);
        log.info("Placed order {} for {}", 42, "ada");
        log.debug("not shown at info");
        assertTrue(output().contains("INFO    orders.OrdersService      Placed order 42 for ada\n"), output());
        assertTrue(!output().contains("not shown"), output());
    }

    @Test
    void slf4jTakesAThrowableAsTheLastArgument() {
        LoggerFactory.getLogger("com.example.X").warn("Retrying {}", "payment", new IllegalStateException("timeout"));
        assertTrue(output().contains("Retrying payment\n"), output());
        assertTrue(output().contains("IllegalStateException: timeout"), output());
    }

    @Test
    void theFluentApiShowsKeyValues() {
        LoggerFactory.getLogger("com.example.X").atInfo().addKeyValue("orderId", 42).log("Shipped");
        assertTrue(output().contains("Shipped  orderId=42\n"), output());
    }

    @Test
    void levelChangesApplyToExistingLoggers() {
        Logger log = LoggerFactory.getLogger("com.example.Chatty");
        log.debug("hidden");
        Logging.configure(new LogSettings(Level.INFO, Map.of("com.example", Level.DEBUG), false, true, false, ""));
        log.debug("shown");
        assertTrue(log.isDebugEnabled());
        assertTrue(!output().contains("hidden") && output().contains("shown"), output());
    }

    @Test
    void theJdkFindsMarlinsSystemLoggerFinder() {
        assertTrue(ServiceLoader.load(System.LoggerFinder.class).stream()
            .anyMatch(p -> p.type() == MarlinLoggerFinder.class));
    }

    @Test
    void systemLoggerLaysOutRequestsAndFormatsParameters() {
        MarlinLoggerFinder finder = new MarlinLoggerFinder();
        finder.getLogger("dev.blackmarlin.requests", getClass().getModule())
            .log(System.Logger.Level.INFO, (Object) new RequestLog("GET", "/users", 200, 2_000_000, null, "id"));
        finder.getLogger("dev.blackmarlin.http", getClass().getModule())
            .log(System.Logger.Level.WARNING, "Slow {0} took {1} ms", "GET /users", 900);
        assertTrue(output().contains("GET     /users                    200    2.0 ms\n"), output());
        assertTrue(output().contains("WARN    marlin.http               Slow GET /users took 900 ms\n"), output());
    }

    @Test
    void javaUtilLoggingIsBridged() {
        Logging.bridgeJul();
        java.util.logging.Logger.getLogger("com.example.legacy.Old")
            .log(java.util.logging.Level.WARNING, "From {0}", "JUL");
        java.util.logging.Logger.getLogger("com.example.legacy.Old").fine("too detailed");
        assertTrue(output().contains("WARN    legacy.Old                From JUL\n"), output());
        assertEquals(-1, output().indexOf("too detailed"), output());
    }
}
