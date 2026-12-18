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
            .assertError("@Every on Reports.sync: a time of day (at = \"10:00\") needs an interval in whole days, such as 1d or 10d, not 6h.");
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
            .assertError("@Cron on Reports.nightly: zone \"Paris\" isn't a time zone");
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
