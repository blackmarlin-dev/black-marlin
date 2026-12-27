package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Cron and @Every: the wiring that registers them, and the mistakes the build catches. */
class ScheduledJobsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.scheduler.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Reports service with {@code body}, listed in a module. */
    private static Compilation reports(String body) {
        return compile("Reports", "public class Reports {\n" + body + "\n}",
            "AppModule", "@Module(providers = Reports.class)\npublic final class AppModule {}");
    }

    @Test
    void theWiringRegistersEachJob() {
        Compilation c = reports("""
            @Cron("0 0 3 * * *") public void nightly() {}
            @Cron(value = "0 30 8 * * MON-FRI", zone = "Europe/Paris", name = "digest") public void digest(JobContext job) {}
            @Every("5m") public void sync() {}
            @Every("${reports.interval:1h}") public void configured() {}
            @Cron("@daily") public void macro() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("dev.blackmarlin.scheduler.Jobs.of(c).job(\"Reports.nightly\", jobContext -> reports.nightly(),"
            + " \"Reports#nightly\")\n            .cron(\"0 0 3 * * *\", \"\");"), wiring);
        assertTrue(wiring.contains(".job(\"digest\", jobContext -> reports.digest(jobContext), \"Reports#digest\")\n"
            + "            .cron(\"0 30 8 * * MON-FRI\", \"Europe/Paris\");"), wiring);
        assertTrue(wiring.contains(".job(\"Reports.sync\", jobContext -> reports.sync(), \"Reports#sync\")\n"
            + "            .every(\"5m\", \"\", \"\");"), wiring);
        assertTrue(wiring.contains(".every(\"${reports.interval:1h}\", \"\", \"\");"), wiring);
    }

    @Test
    void aJobIsPublic() {
        reports("@Cron(\"0 0 3 * * *\") void nightly() {}").assertError("@Cron method Reports.nightly must be public and not static");
    }

    @Test
    void aJobIsNotStatic() {
        reports("@Every(\"5m\") public static void sync() {}").assertError("@Every method Reports.sync must be public and not static");
    }

    @Test
    void aJobTakesNothingOrAJobContext() {
        reports("@Every(\"5m\") public void sync(String region) {}")
            .assertError("Reports.sync is a scheduled job, so it takes no parameters, or one JobContext");
    }

    @Test
    void stackedSchedulesAreOneJob() {
        Compilation c = reports("""
            @Cron("0 0 9 * * TUE")
            @Cron("0 30 18 * * SUN")
            @Cron(value = "0 0 23 L * *", name = "digest")
            @Every(value = "10d", at = "10am", zone = "Africa/Lagos")
            public void send() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(String.join("\n",
            "        dev.blackmarlin.scheduler.Jobs.of(c).job(\"digest\", jobContext -> reports.send(), \"Reports#send\")",
            "            .cron(\"0 0 9 * * TUE\", \"\")",
            "            .cron(\"0 30 18 * * SUN\", \"\")",
            "            .cron(\"0 0 23 L * *\", \"\")",
            "            .every(\"10d\", \"10am\", \"Africa/Lagos\");")), wiring);
    }

    @Test
    void aStackedJobHasOneName() {
        reports("@Cron(value = \"0 0 9 * * TUE\", name = \"a\") @Cron(value = \"0 0 9 * * SUN\", name = \"b\") public void send() {}")
            .assertError("Reports.send is named both \"a\" and \"b\". It's one job: name it once.");
    }

    @Test
    void aTimeOfDayNeedsWholeDays() {
        reports("@Every(value = \"6h\", at = \"10:00\") public void sync() {}")
            .assertError("@Every on Reports.sync: a time of day (at = \"10:00\") needs an interval of a day or more, such as 1d, 1w or 1mo, not 6h.");
    }

    @Test
    void calendarSchedulesAreWiredWithTheirDaysTimesAndStart() {
        Compilation c = reports("""
            @Every(value = "3 months", on = "last", at = "18:00", zone = "Africa/Lagos") public void quarterly() {}
            @Every(value = Repeat.WEEKLY, on = {"MON", "THU"}, at = {"09:00", "5:30pm"}) public void weekly() {}
            @Every(value = Repeat.MONTHLY, on = "first MON") public void monthly() {}
            @Every(value = Repeat.YEARLY, on = "MAR 15") public void yearly() {}
            @Every(value = "2w", on = "${digest.day:MON}", from = "2027-01-04") public void fortnightly() {}
            @Every(value = "1d", at = {"09:00", "18:30"}) public void twice() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        for (String line : java.util.List.of(
                ".every(\"3 months\", java.util.List.of(\"last\"), java.util.List.of(\"18:00\"), \"\", \"Africa/Lagos\");",
                ".every(\"1w\", java.util.List.of(\"MON\", \"THU\"), java.util.List.of(\"09:00\", \"5:30pm\"), \"\", \"\");",
                ".every(\"1mo\", java.util.List.of(\"first MON\"), java.util.List.of(), \"\", \"\");",
                ".every(\"1y\", java.util.List.of(\"MAR 15\"), java.util.List.of(), \"\", \"\");",
                ".every(\"2w\", java.util.List.of(\"${digest.day:MON}\"), java.util.List.of(), \"2027-01-04\", \"\");",
                ".every(\"1d\", java.util.List.of(), java.util.List.of(\"09:00\", \"18:30\"), \"\", \"\");")) {
            assertTrue(wiring.contains(line), line + "\n" + wiring);
        }
    }

    @Test
    void anUppercaseMIsAmbiguous() {
        reports("@Every(\"1M\") public void sync() {}")
            .assertError("@Every on Reports.sync: \"1M\" could mean minutes or months. Write 1m for minutes or 1mo for months.");
    }

    @Test
    void anUnknownUnitIsRefused() {
        reports("@Every(\"3 fortnights\") public void sync() {}")
            .assertError("\"3 fortnights\" isn't an interval. Use 500ms, 30s, 5m, 1h, 1d, 2w, 3mo, 1y");
    }

    @Test
    void onNeedsWeeksMonthsOrYears() {
        reports("@Every(value = \"5m\", on = \"MON\") public void sync() {}")
            .assertError("on = \"MON\" needs an interval in weeks, months or years, such as 1w or 3mo, not 5m.");
        reports("@Every(value = \"1d\", on = \"MON\") public void sync() {}")
            .assertError("on = \"MON\" needs an interval in weeks, months or years, such as 1w or 3mo. For days, leave on out.");
    }

    @Test
    void weeksTakeWeekdays() {
        reports("@Every(value = \"1w\", on = \"15\") public void sync() {}")
            .assertError("on = \"15\" isn't a weekday. With weeks, name days: MON, TUE");
    }

    @Test
    void monthsTakeDaysOfTheMonth() {
        reports("@Every(value = \"1mo\", on = \"fifth MON\") public void sync() {}")
            .assertError("on = \"fifth MON\" isn't a day of the month. With months, write a day from 1 to 31, last, or a weekday");
        reports("@Every(value = \"1mo\", on = \"32\") public void sync() {}").assertError("on = \"32\" isn't a day of the month.");
    }

    @Test
    void yearsTakeDates() {
        reports("@Every(value = \"1y\", on = \"FEB 30\") public void sync() {}").assertError("on = \"FEB 30\": February has no day 30.");
        reports("@Every(value = \"1y\", on = \"March\") public void sync() {}")
            .assertError("on = \"March\" isn't a date. With years, write a month and a day, such as MAR 15.");
    }

    @Test
    void aTimeIsListedOnce() {
        reports("@Every(value = \"1d\", at = {\"09:00\", \"9am\"}) public void sync() {}").assertError("at lists 09:00 twice. Keep one.");
    }

    @Test
    void fromIsADateForLongIntervals() {
        reports("@Every(value = \"1w\", from = \"next monday\") public void sync() {}")
            .assertError("from = \"next monday\" isn't a date. Write it as 2027-02-01.");
        reports("@Every(value = \"5m\", from = \"2027-01-01\") public void sync() {}")
            .assertError("from needs an interval of a day or more, such as 1d, 1w or 1mo, not 5m.");
    }

    @Test
    void aTimeOfDayIsATime() {
        reports("@Every(value = \"1d\", at = \"noon\") public void sync() {}")
            .assertError("\"noon\" isn't a time of day. Use 10:00, 22:30, 10am or 6:30pm.");
    }

    @Test
    void aCronExpressionHasSixOrFiveFields() {
        reports("@Cron(\"0 0 3 * *  * *\") public void nightly() {}").assertError("has 7 fields. Use six (second minute hour");
    }

    @Test
    void cronValuesAreInRange() {
        reports("@Cron(\"0 61 3 * * *\") public void nightly() {}").assertError("@Cron on Reports.nightly: the minute 61 is outside 0-59");
    }

    @Test
    void cronNamesAreChecked() {
        reports("@Cron(\"0 0 3 * * MONDAY\") public void nightly() {}")
            .assertError("isn't a valid day of week field", "or names such as MON");
    }

    @Test
    void cronRangesRunForwards() {
        reports("@Cron(\"0 0 18-6 * * *\") public void nightly() {}").assertError("the hour range 18-6 runs backwards");
    }

    @Test
    void cronMacrosAreKnown() {
        reports("@Cron(\"@fortnightly\") public void nightly() {}").assertError("\"@fortnightly\" isn't a cron macro");
    }

    @Test
    void cronZonesAreChecked() {
        reports("@Cron(value = \"0 0 3 * * *\", zone = \"Paris\") public void nightly() {}")
            .assertError("@Cron on Reports.nightly: zone \"Paris\" isn't a time zone: write Europe/Paris.");
        reports("@Cron(value = \"0 0 3 * * *\", zone = \"Mars\") public void nightly() {}")
            .assertError("zone \"Mars\" isn't a time zone. Use a region such as Europe/Paris, or UTC.");
    }

    @Test
    void anIntervalIsADuration() {
        reports("@Every(\"five minutes\") public void sync() {}").assertError("\"five minutes\" isn't an interval. Use 500ms, 30s");
    }

    @Test
    void anIntervalIsNotTooShort() {
        reports("@Every(\"1ms\") public void sync() {}").assertError("\"1ms\" is too short");
    }

    @Test
    void jobsGoOnProvidersNotControllers() {
        compile("Admin", "@Controller(\"/admin\") @Public\npublic class Admin {\n@Get public String hi() { return \"hi\"; }\n"
                + "@Every(\"5m\") public void sync() {}\n}",
            "AppModule", "@Module(controllers = Admin.class)\npublic final class AppModule {}")
            .assertError("@Cron and @Every go on a provider, not a controller");
    }

    @Test
    void jobNamesAreUnique() {
        reports("@Every(value = \"5m\", name = \"sync\") public void a() {}\n@Every(value = \"1h\", name = \"sync\") public void b() {}")
            .assertError("Two jobs are named sync");
    }

    @Test
    void aJobClassNoModuleListsIsAWarning() {
        Compilation c = compile("Reports", "public class Reports {\n@Every(\"5m\") public void sync() {}\n}",
            "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        c.assertWarning("Reports has scheduled jobs but no @Module lists it in providers, so they never run");
    }

    @Test
    void configuredSchedulesAreCheckedAtStartup() {
        reports("@Cron(\"${reports.cron}\") public void nightly() {}\n@Every(\"-\") public void off() {}").assertSucceeded();
    }
}
