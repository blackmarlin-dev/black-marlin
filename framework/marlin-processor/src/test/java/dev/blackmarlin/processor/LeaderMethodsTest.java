package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Leader: the wiring that registers it, and the mistakes the build catches. */
class LeaderMethodsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.locks.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Feed service with {@code body}, listed in a module. */
    private static Compilation feed(String body) {
        return compile("Feed", "public class Feed {\n" + body + "\n}",
            "AppModule", "@Module(providers = Feed.class)\npublic final class AppModule {}");
    }

    @Test
    void theWiringRegistersEachLeader() {
        Compilation c = feed("""
            @Leader("inventory:warehouse-feed") public void read() throws InterruptedException {}
            @Leader(value = "reports", lease = "2m") public void report() {}
            @Leader(value = "pings", lease = "500ms") public void ping() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("        dev.blackmarlin.locks.Leaders.of(c).leader(\"inventory:warehouse-feed\", () -> feed.read(),"
            + " \"Feed#read\", 30000L);"), wiring);
        assertTrue(wiring.contains(".leader(\"reports\", () -> feed.report(), \"Feed#report\", 120000L);"), wiring);
        assertTrue(wiring.contains(".leader(\"pings\", () -> feed.ping(), \"Feed#ping\", 500L);"), wiring);
    }

    @Test
    void aLeaderIsPublicAndNotStatic() {
        feed("@Leader(\"feed\") void read() {}").assertError("@Leader method Feed.read must be public and not static");
        feed("@Leader(\"feed\") public static void read() {}").assertError("@Leader method Feed.read must be public and not static");
    }

    @Test
    void aLeaderTakesNothing() {
        Compilation c = feed("@Leader(\"feed\") public void read(String from) {}");
        c.assertError("Feed.read is a @Leader, so it takes nothing: read(). Inject what it needs into Feed's constructor.");
        // AppModule lists Feed: the mistake is the parameter, not a missing provider.
        assertTrue(c.warnings().stream().noneMatch(w -> w.contains("no @Module lists it")), c.warnings().toString());
    }

    @Test
    void aLeaderReturnsVoid() {
        feed("@Leader(\"feed\") public int read() { return 1; }")
            .assertError("@Leader method Feed.read returns int, but nothing reads it. Make it return void.");
    }

    @Test
    void namesAndLeasesAreChecked() {
        feed("@Leader(\" \") public void read() {}").assertError("@Leader on Feed.read needs a lock name of 1 to 200 characters");
        feed("@Leader(value = \"feed\", lease = \"30\") public void read() {}")
            .assertError("@Leader on Feed.read: lease \"30\" isn't a duration of at least 100ms");
        feed("@Leader(value = \"feed\", lease = \"50ms\") public void read() {}")
            .assertError("@Leader on Feed.read: lease \"50ms\" isn't a duration of at least 100ms");
    }

    @Test
    void aLockHasOneLeader() {
        feed("@Leader(\"feed\") public void a() {}\n@Leader(\"feed\") public void b() {}")
            .assertError("Two @Leader methods use lock feed: Feed.a and Feed.b");
    }

    @Test
    void leadersGoOnProvidersNotControllers() {
        compile("Admin", "@Controller(\"/admin\") @Public\npublic class Admin {\n@Get public String hi() { return \"hi\"; }\n"
                + "@Leader(\"feed\") public void read() {}\n}",
            "AppModule", "@Module(controllers = Admin.class)\npublic final class AppModule {}")
            .assertError("@Leader goes on a provider, not a controller");
    }

    @Test
    void aLeaderClassNoModuleListsIsAWarning() {
        Compilation c = compile("Feed", "public class Feed {\n@Leader(\"feed\") public void read() {}\n}",
            "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        c.assertWarning("Feed has @Leader methods but no @Module lists it in providers, so they never run");
    }
}
