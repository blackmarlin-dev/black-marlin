package dev.blackmarlin.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConsoleRendererTest {

    private static final Instant T = Instant.parse("2026-12-17T11:07:01.204Z");

    private static ConsoleRenderer renderer(boolean color, boolean unicode, boolean allFrames) {
        return new ConsoleRenderer(new LogSettings(Level.INFO, Map.of(), color, unicode, allFrames,
            "com.example.shop"), ZoneOffset.UTC);
    }

    private static ConsoleRenderer plain() {
        return renderer(false, true, false);
    }

    private static LogEvent event(Level level, String logger, String message) {
        return new LogEvent(T, level, logger, message, null, List.of(), null);
    }

    @Test
    void aLogLineHasTimeLevelLoggerAndMessageInColumns() {
        assertEquals("11:07:01.204  INFO    users.UsersService        Created user 42\n",
            plain().event(event(Level.INFO, "com.example.shop.users.UsersService", "Created user 42")));
    }

    @Test
    void loggerNamesAreShortened() {
        ConsoleRenderer r = plain();
        assertEquals("marlin.http", r.shortName("dev.blackmarlin.http"));
        assertEquals("marlin", r.shortName("dev.blackmarlin"));
        assertEquals("users.UsersService", r.shortName("com.example.shop.users.UsersService"));
        assertEquals("Main", r.shortName("com.example.shop.Main"));
        assertEquals("hikari.HikariDataSource", r.shortName("com.zaxxer.hikari.HikariDataSource"));
        assertEquals("orders", r.shortName("orders"));
    }

    @Test
    void requestLinesShowStatusDurationAndWhyA4xxFailed() {
        ConsoleRenderer r = plain();
        assertEquals("11:07:01.204  GET     /users/42                 200    3.1 ms\n",
            r.request(new RequestLog("GET", "/users/42", 200, 3_100_000, null, "3f9a1c2b"), T));
        assertEquals("11:07:01.204  POST    /users                    400    1.0 ms   2 fields are invalid: name, email\n",
            r.request(new RequestLog("POST", "/users", 400, 1_000_000, "2 fields are invalid: name, email", "3f9a1c2b"), T));
    }

    @Test
    void a5xxLineCarriesTheRequestIdToFindItsError() {
        assertEquals("11:07:01.204  DELETE  /orders/7                 500     12 ms   req 3f9a1c2b\n",
            plain().request(new RequestLog("DELETE", "/orders/7", 500, 12_300_000, null, "3f9a1c2b"), T));
    }

    @Test
    void theNameColumnWidensForLongerNamesUpToALimit() {
        ConsoleRenderer r = plain();
        String path = "/api/v1/customers/42/addresses";
        assertTrue(r.request(new RequestLog("GET", path, 200, 0, null, "a"), T).contains(path + "  200"));
        assertTrue(r.event(event(Level.INFO, "x.Short", "m")).contains("Short" + " ".repeat(path.length() - 7) + "  m"),
            "later lines keep the wider column");
        String huge = "/" + "x".repeat(60);
        assertTrue(r.request(new RequestLog("GET", huge, 200, 0, null, "a"), T).contains(huge + "  200"),
            "a very long name overflows instead of widening the column for good");
    }

    @Test
    void warningsInARequestNameItsIdButInfoDoesNot() {
        ConsoleRenderer r = plain();
        String warn = r.event(new LogEvent(T, Level.WARN, "x.Pay", "Card declined", null, List.of(), "3f9a1c2b"));
        assertTrue(warn.endsWith("Card declined  req 3f9a1c2b\n"), warn);
        String info = r.event(new LogEvent(T, Level.INFO, "x.Pay", "Charged", null, List.of(), "3f9a1c2b"));
        assertFalse(info.contains("3f9a1c2b"), info);
    }

    @Test
    void keyValuesFollowTheMessage() {
        String line = plain().event(new LogEvent(T, Level.INFO, "x.Pay", "Charged", null,
            List.of(Map.entry("amount", 1200), Map.entry("currency", "EUR")), null));
        assertTrue(line.endsWith("Charged  amount=1200 currency=EUR\n"), line);
    }

    @Test
    void laterLinesOfAMessageAreIndented() {
        String text = plain().event(event(Level.INFO, "x.Y", "first\nsecond\n"));
        assertTrue(text.endsWith("first\n              second\n"), text);
    }

    @Test
    void stackTracesShowYourFramesAndFoldTheRest() {
        NullPointerException error = new NullPointerException("p is null");
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("java.util.Objects", "requireNonNull", "Objects.java", 233),
            new StackTraceElement("com.example.shop.payments.PaymentsService", "find", "PaymentsService.java", 31),
            new StackTraceElement("com.example.shop.payments.PaymentsModule_Wiring", "lambda$wire$0", "PaymentsModule_Wiring.java", 40),
            new StackTraceElement("dev.blackmarlin.core.http.HttpPipeline", "runChain", "HttpPipeline.java", 90),
            new StackTraceElement("com.example.shop.payments.PaymentsController", "get", "PaymentsController.java", 18),
            new StackTraceElement("java.lang.Thread", "run", "Thread.java", 1583),
        });
        IOException cause = new IOException("disk full");
        cause.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("java.io.FileOutputStream", "write", null, -1),
        });
        error.initCause(cause);

        String text = plain().event(new LogEvent(T, Level.ERROR, "dev.blackmarlin.http", "Unhandled error on GET /payments/7",
            error, List.of(), null));
        assertEquals("""
            11:07:01.204  ERROR   marlin.http               Unhandled error on GET /payments/7
                          NullPointerException: p is null
                            at java.util.Objects.requireNonNull(Objects.java:233)
                            at com.example.shop.payments.PaymentsService.find(PaymentsService.java:31)
                            at com.example.shop.payments.PaymentsController.get(PaymentsController.java:18)
                            … 3 more frames (MARLIN_LOG_FRAMES=all shows them)
                          Caused by: IOException: disk full
                            at java.io.FileOutputStream.write(Unknown Source)
            """, text);
    }

    @Test
    void withAllFramesNothingIsFolded() {
        RuntimeException error = new IllegalStateException("bad");
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("dev.blackmarlin.core.A", "a", "A.java", 1),
            new StackTraceElement("com.example.shop.B", "b", "B.java", 2),
            new StackTraceElement("java.lang.Thread", "run", "Thread.java", 3),
        });
        String text = renderer(false, true, true).event(new LogEvent(T, Level.ERROR, "x.Y", "m", error, List.of(), null));
        assertTrue(text.contains("at java.lang.Thread.run(Thread.java:3)"), text);
        assertFalse(text.contains("more frame"), text);
    }

    @Test
    void aLibraryFailingOnItsOwnShowsItsFirstFrames() {
        RuntimeException error = new RuntimeException("pool closed");
        StackTraceElement[] frames = new StackTraceElement[10];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = new StackTraceElement("com.zaxxer.hikari.Pool", "m" + i, "Pool.java", i);
        }
        error.setStackTrace(frames);
        ConsoleRenderer withoutAppPackage = new ConsoleRenderer(new LogSettings(Level.INFO, Map.of(), false, true,
            false, "com.example.shop"), ZoneOffset.UTC);
        String text = withoutAppPackage.event(new LogEvent(T, Level.ERROR, "x.Y", "m", error, List.of(), null));
        assertTrue(text.contains("Pool.m5(Pool.java:5)"), text);
        assertFalse(text.contains("Pool.m6("), text);
        assertTrue(text.contains("… 4 more frames"), text);
    }

    @Test
    void colourMarksLevelsAndStatuses() {
        ConsoleRenderer r = renderer(true, true, false);
        assertTrue(r.request(new RequestLog("GET", "/x", 404, 0, "No route", "a"), T).contains("\u001B[33m404\u001B[0m"));
        assertTrue(r.request(new RequestLog("GET", "/x", 201, 0, null, "a"), T).contains("\u001B[32m201\u001B[0m"));
        assertTrue(r.event(event(Level.ERROR, "x.Y", "m")).contains("\u001B[31;1mERROR  \u001B[0m"));
        assertFalse(plain().event(event(Level.ERROR, "x.Y", "m")).contains("\u001B"), "no colour means no escape codes");
    }

    @Test
    void theBannerListsWhereToGo() {
        StartupBanner banner = new StartupBanner("0.1.0", "shop-api", 182, List.of(
            StartupBanner.Row.of("listening", "http://127.0.0.1:8080"),
            StartupBanner.Row.of("routes", "9 routes", "modules style")));
        assertEquals("""

              ◆ Black Marlin 0.1.0  ·  shop-api  ·  ready in 182 ms

                listening  http://127.0.0.1:8080
                routes     9 routes · modules style

            """, plain().banner(banner));
        String ascii = renderer(false, false, false).banner(banner);
        assertTrue(ascii.contains("* Black Marlin 0.1.0  -  shop-api  -  ready in 182 ms"), ascii);
        assertTrue(ascii.contains("9 routes, modules style"), ascii);
    }

    @Test
    void durationsKeepTheirPrecisionReadable() {
        assertEquals("0.4 ms", ConsoleRenderer.duration(400_000));
        assertEquals("12 ms", ConsoleRenderer.duration(12_300_000));
        assertEquals("1.23 s", ConsoleRenderer.duration(1_234_000_000));
    }
}
