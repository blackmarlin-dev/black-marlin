package dev.blackmarlin.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR 0038: weeks, months and years, on days, several times, and a cycle start. */
class CalendarScheduleTest {

    private static Trigger trigger(String interval, List<String> on, List<String> at, String from, String zone, String... args) {
        Config config = Config.load(Path.of("build", "no-config"), args, Map.of(), CalendarScheduleTest.class.getClassLoader());
        Job job = new Job("job", List.of(Job.Schedule.every(interval, on, at, from, zone)), j -> { }, "Jobs#run");
        return new Scheduler(config, List.of(job), null, Clock.systemUTC()).trigger("job");
    }

    private static Trigger trigger(String interval, List<String> on, List<String> at) {
        return trigger(interval, on, at, "", "");
    }

    private static List<String> runs(Trigger trigger, String after, int n) {
        return Scheduler.upcoming(trigger, Instant.parse(after), n);
    }

    private static String fails(String interval, List<String> on, List<String> at, String from) {
        return assertThrows(IllegalStateException.class, () -> trigger(interval, on, at, from, "")).getMessage();
    }

    @Test
    void quarterlyOnTheLastDay() {
        Trigger t = trigger("3 months", List.of("last"), List.of("18:00"), "", "Africa/Lagos");
        assertEquals("every 3 months on the last day at 18:00 (Africa/Lagos)", t.describe());
        assertEquals(List.of("2027-01-31T17:00:00Z", "2027-04-30T17:00:00Z", "2027-07-31T17:00:00Z", "2027-10-31T17:00:00Z"),
            runs(t, "2026-12-20T00:00:00Z", 4));
    }

    @Test
    void weeklyOnSeveralDaysAtSeveralTimes() {
        Trigger t = trigger(Repeat.WEEKLY, List.of("THU", "MON"), List.of("17:30", "09:00"));
        assertEquals("every week on Thursday and Monday at 09:00 and 17:30 (UTC)", t.describe());
        // 2026-12-20 is a Sunday.
        assertEquals(List.of("2026-12-21T09:00:00Z", "2026-12-21T17:30:00Z", "2026-12-24T09:00:00Z", "2026-12-24T17:30:00Z",
            "2026-12-28T09:00:00Z"), runs(t, "2026-12-20T00:00:00Z", 5));
    }

    @Test
    void everyOtherWeekCountsFromMonday1969OrFromADate() {
        Trigger t = trigger(Repeat.FORTNIGHTLY, List.of("MON"), List.of("09:00"));
        List<String> runs = runs(t, "2026-12-20T00:00:00Z", 3);
        assertEquals(14, java.time.Duration.between(Instant.parse(runs.get(0)), Instant.parse(runs.get(1))).toDays());
        assertEquals(14, java.time.Duration.between(Instant.parse(runs.get(1)), Instant.parse(runs.get(2))).toDays());

        // From a date: that week is the first, and nothing runs before it.
        Trigger from = trigger("2w", List.of("MON"), List.of("09:00"), "2027-01-11", "");
        assertEquals(List.of("2027-01-11T09:00:00Z", "2027-01-25T09:00:00Z"), runs(from, "2026-12-20T00:00:00Z", 2));
        Trigger other = trigger("2w", List.of("MON"), List.of("09:00"), "2027-01-18", "");
        assertEquals(List.of("2027-01-18T09:00:00Z", "2027-02-01T09:00:00Z"), runs(other, "2026-12-20T00:00:00Z", 2));
        assertTrue(from.describe().endsWith(", from 2027-01-11 (UTC)"), from.describe());
    }

    @Test
    void weekdaysOfTheMonth() {
        Trigger first = trigger(Repeat.MONTHLY, List.of("first MON"), List.of("10:00"));
        assertEquals("every month on the first Monday at 10:00 (UTC)", first.describe());
        assertEquals(List.of("2027-01-04T10:00:00Z", "2027-02-01T10:00:00Z", "2027-03-01T10:00:00Z"),
            runs(first, "2026-12-20T00:00:00Z", 3));
        Trigger last = trigger("1mo", List.of("last FRI"), List.of());
        assertEquals(List.of("2026-12-25T00:00:00Z", "2027-01-29T00:00:00Z", "2027-02-26T00:00:00Z"),
            runs(last, "2026-12-20T00:00:00Z", 3));
        Trigger fourth = trigger("1mo", List.of("fourth sunday"), List.of());
        assertEquals(List.of("2027-01-24T00:00:00Z"), runs(fourth, "2026-12-31T00:00:00Z", 1));
    }

    @Test
    void aDayTheMonthDoesntHaveIsItsLastDay() {
        Trigger t = trigger("1 month", List.of("31", "15"), List.of("08:00"));
        assertEquals("every month on the 31st and the 15th at 08:00 (UTC)", t.describe());
        assertEquals(List.of("2027-02-15T08:00:00Z", "2027-02-28T08:00:00Z", "2027-03-15T08:00:00Z", "2027-03-31T08:00:00Z",
            "2027-04-15T08:00:00Z", "2027-04-30T08:00:00Z"), runs(t, "2027-02-01T00:00:00Z", 6));
        Trigger empty = trigger(Repeat.MONTHLY, List.of(), List.of());
        assertEquals(List.of("2027-01-01T00:00:00Z"), runs(empty, "2026-12-20T00:00:00Z", 1));
    }

    @Test
    void yearlyOnADate() {
        Trigger t = trigger(Repeat.YEARLY, List.of("MAR 15"), List.of("9am"));
        assertEquals("every year on 15 March at 09:00 (UTC)", t.describe());
        assertEquals(List.of("2027-03-15T09:00:00Z", "2028-03-15T09:00:00Z"), runs(t, "2026-12-20T00:00:00Z", 2));
        Trigger leap = trigger("1y", List.of("29 feb"), List.of());
        assertEquals(List.of("2027-02-28T00:00:00Z", "2028-02-29T00:00:00Z", "2029-02-28T00:00:00Z"),
            runs(leap, "2026-12-20T00:00:00Z", 3));
        Trigger empty = trigger("1y", List.of(), List.of());
        assertEquals(List.of("2027-01-01T00:00:00Z"), runs(empty, "2026-12-20T00:00:00Z", 1));
    }

    @Test
    void daysWithSeveralTimesAndAStart() {
        Trigger t = trigger("1d", List.of(), List.of("09:00", "18:30"));
        assertEquals(List.of("2026-12-20T09:00:00Z", "2026-12-20T18:30:00Z", "2026-12-21T09:00:00Z"),
            runs(t, "2026-12-20T00:00:00Z", 3));
        Trigger from = trigger("3d", List.of(), List.of(), "2027-01-02", "");
        assertEquals(List.of("2027-01-02T00:00:00Z", "2027-01-05T00:00:00Z"), runs(from, "2026-12-20T00:00:00Z", 2));
    }

    @Test
    void theLocalTimeHoldsAcrossClockChanges() {
        Trigger t = trigger("1w", List.of("SUN"), List.of("02:30", "12:00"), "", "Europe/Paris");
        // On 28 March 2027 Paris skips 02:00–03:00: 02:30 runs at the first moment after the gap.
        List<String> runs = runs(t, "2027-03-27T00:00:00Z", 2);
        assertEquals(List.of("2027-03-28T01:30:00Z", "2027-03-28T10:00:00Z"), runs);
        // On 31 October 2027 02:30 happens twice; it runs once, at the first.
        assertEquals(List.of("2027-10-31T00:30:00Z", "2027-10-31T11:00:00Z"), runs(t, "2027-10-30T00:00:00Z", 2));
    }

    @Test
    void schedulesFromConfiguration() {
        Trigger t = trigger("${billing.every:1mo}", List.of("${billing.on:1}"), List.of("${billing.at:06:00}"), "", "",
            "--billing.every=3mo", "--billing.on=last");
        assertEquals("every 3 months on the last day at 06:00 (UTC)", t.describe());
    }

    @Test
    void mistakesNameTheFix() {
        List<String> messages = new ArrayList<>();
        messages.add(fails("1M", List.of(), List.of(), ""));
        messages.add(fails("5m", List.of("MON"), List.of(), ""));
        messages.add(fails("1d", List.of("MON"), List.of(), ""));
        messages.add(fails("1mo", List.of("MON"), List.of(), ""));
        messages.add(fails("1w", List.of("15"), List.of(), ""));
        messages.add(fails("1mo", List.of("fifth MON"), List.of(), ""));
        messages.add(fails("1y", List.of("FEB 30"), List.of(), ""));
        messages.add(fails("1y", List.of("March"), List.of(), ""));
        messages.add(fails("1w", List.of(), List.of("09:00", "9am"), ""));
        messages.add(fails("1w", List.of(), List.of(), "next monday"));
        messages.add(fails("5m", List.of(), List.of(), "2027-01-01"));
        messages.add(fails("3 fortnights", List.of(), List.of(), ""));
        List<String> expected = List.of(
            "\"1M\" could mean minutes or months. Write 1m for minutes or 1mo for months.",
            "runs every 5m on MON, which needs an interval in weeks, months or years",
            "on needs an interval in weeks, months or years, such as 1w or 3mo. For days, leave on out.",
            "on = \"MON\" isn't a day of the month. With months, write a day from 1 to 31, last, or a weekday such as first MON",
            "on = \"15\" isn't a weekday. With weeks, name days: MON, TUE",
            "on = \"fifth MON\" isn't a day of the month",
            "on = \"FEB 30\": February has no day 30.",
            "on = \"March\" isn't a date. With years, write a month and a day, such as MAR 15.",
            "lists 09:00 twice in at. Keep one.",
            "starts from \"next monday\", which isn't a date. Write it as 2027-02-01.",
            "runs every 5m from 2027-01-01, which needs an interval of a day or more",
            "\"3 fortnights\" isn't an interval. Use 500ms, 30s, 5m, 1h, 1d, 2w, 3mo, 1y");
        for (int i = 0; i < expected.size(); i++) {
            assertTrue(messages.get(i).contains(expected.get(i)), "expected «" + expected.get(i) + "» in: " + messages.get(i));
            assertTrue(messages.get(i).startsWith("Job job (Jobs#run)"), messages.get(i));
        }
    }

    @Test
    void shortIntervalsStayOnTheEpochGrid() {
        Trigger t = trigger("90 seconds", List.of(), List.of());
        assertEquals("every 90 seconds", t.describe());
        assertEquals(List.of("2026-12-20T00:01:30Z"), runs(t, "2026-12-20T00:00:00Z", 1));
    }
}
