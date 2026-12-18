package dev.blackmarlin.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class CronExpressionTest {

    private static final ZoneId UTC = ZoneId.of("UTC");
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    private static String next(String cron, String after, ZoneId zone) {
        return CronExpression.parse(cron).next(ZonedDateTime.of(java.time.LocalDateTime.parse(after), zone)).orElseThrow()
            .toOffsetDateTime().toString();
    }

    @Test
    void dailyAtThree() {
        assertEquals("2026-03-10T03:00Z", next("0 0 3 * * *", "2026-03-09T03:00:00", UTC));
        assertEquals("2026-03-09T03:00Z", next("0 0 3 * * *", "2026-03-09T02:59:59", UTC));
    }

    @Test
    void fiveFieldsHaveNoSeconds() {
        assertEquals("2026-03-09T10:15Z", next("15 10 * * *", "2026-03-09T09:00:00", UTC));
    }

    @Test
    void stepsRangesListsAndNames() {
        assertEquals("2026-03-09T09:15Z", next("0 */15 * * * *", "2026-03-09T09:00:00", UTC));
        assertEquals("2026-03-09T09:50Z", next("0 10-50/20 * * * *", "2026-03-09T09:30:00", UTC));
        // 2026-03-13 is a Friday; the next weekday morning is Monday the 16th.
        assertEquals("2026-03-16T08:30Z", next("0 30 8 * * MON-FRI", "2026-03-13T09:00:00", UTC));
        assertEquals("2026-04-01T00:00Z", next("0 0 0 1 APR,OCT *", "2026-03-09T00:00:00", UTC));
        assertEquals("2026-03-15T00:00Z", next("0 0 0 * * 7", "2026-03-09T00:00:00", UTC), "7 is Sunday");
    }

    @Test
    void lastDayOfTheMonth() {
        assertEquals("2026-02-28T23:00Z", next("0 0 23 L * *", "2026-02-01T00:00:00", UTC));
        assertEquals("2028-02-29T23:00Z", next("0 0 23 L 2 *", "2027-03-01T00:00:00", UTC));
    }

    @Test
    void bothDayFieldsMatchEitherAsInUnixCron() {
        // The 13th, or any Friday: Friday the 6th of March 2026 comes first.
        assertEquals("2026-03-06T00:00Z", next("0 0 0 13 * FRI", "2026-03-01T00:00:00", UTC));
    }

    @Test
    void macros() {
        assertEquals("2026-03-09T10:00Z", next("@hourly", "2026-03-09T09:00:00", UTC));
        assertEquals("2027-01-01T00:00Z", next("@yearly", "2026-03-09T09:00:00", UTC));
    }

    @Test
    void aTimeSkippedBySpringForwardRunsAfterTheChange() {
        // Paris skips 02:00-03:00 on 29 March 2026; 02:30 runs at 03:30 local, once.
        assertEquals("2026-03-29T03:30+02:00", next("0 30 2 * * *", "2026-03-28T03:00:00", PARIS));
        assertEquals("2026-03-30T02:30+02:00", next("0 30 2 * * *", "2026-03-29T03:30:00", PARIS));
    }

    @Test
    void aTimeRepeatedByFallBackRunsOnce() {
        // Paris repeats 02:00-03:00 on 25 October 2026.
        String first = next("0 30 2 * * *", "2026-10-25T00:00:00", PARIS);
        assertEquals("2026-10-25T02:30+02:00", first);
        ZonedDateTime after = ZonedDateTime.parse(first + "[Europe/Paris]");
        assertEquals("2026-10-26T02:30+01:00",
            CronExpression.parse("0 30 2 * * *").next(after).orElseThrow().toOffsetDateTime().toString());
    }

    @Test
    void aDateThatNeverComesHasNoNextRun() {
        assertTrue(CronExpression.parse("0 0 0 30 2 *").next(ZonedDateTime.now(UTC)).isEmpty());
    }

    @Test
    void mistakesSayWhatsWrong() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("0 0 3 * *  * *")).getMessage()
            .contains("has 7 fields"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("0 0 24 * * *")).getMessage()
            .contains("The hour 24 is outside 0-23"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("0 0 3 * * MONDAY")).getMessage()
            .contains("or names such as MON"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CronExpression.parse("? 0 3 * * *")).getMessage()
            .contains("isn't a valid second field"));
    }
}
