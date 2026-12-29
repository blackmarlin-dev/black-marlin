package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @OnEvent (ADR 0089): the wiring that registers it, AppEvents injected, and the mistakes the build catches. */
class AppEventListenersTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.events.*;
        import java.util.List;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Receipts service with {@code body}, listed in a module, and an OrderPlaced record. */
    private static Compilation receipts(String body) {
        return compile("OrderPlaced", "public record OrderPlaced(String id) {}",
            "Receipts", "public class Receipts {\n" + body + "\n}",
            "AppModule", "@Module(providers = Receipts.class)\npublic final class AppModule {}");
    }

    @Test
    void theWiringRegistersEachListener() {
        Compilation c = receipts("""
            @OnEvent public void log(OrderPlaced event) {}
            @OnEvent(when = OnEvent.When.AFTER_COMMIT, async = true, order = -1) public void send(OrderPlaced placed) throws Exception {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(String.join("\n",
            "        dev.blackmarlin.events.AppEvents.of(c).on(shop.OrderPlaced.class,",
            "            event -> receipts.log(event), dev.blackmarlin.events.OnEvent.When.NOW, false, 0, \"Receipts#log\");")),
            wiring);
        assertTrue(wiring.contains("event -> receipts.send(event), dev.blackmarlin.events.OnEvent.When.AFTER_COMMIT, true, -1,"
            + " \"Receipts#send\");"), wiring);
    }

    @Test
    void theMetadataListsEachEventsListeners() {
        Compilation c = receipts("""
            @OnEvent public void log(OrderPlaced event) {}
            @OnEvent(when = OnEvent.When.AFTER_COMMIT, async = true, order = -1) public void send(OrderPlaced placed) {}
            """);
        c.assertSucceeded();
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"appEvents\": [{\"type\":\"shop.OrderPlaced\",\"listeners\":["
            + "{\"source\":\"shop.Receipts#log\",\"when\":\"NOW\",\"async\":false,\"order\":0},"
            + "{\"source\":\"shop.Receipts#send\",\"when\":\"AFTER_COMMIT\",\"async\":true,\"order\":-1}]}]"), metadata);
    }

    @Test
    void providersInjectAppEvents() {
        Compilation c = compile("OrderPlaced", "public record OrderPlaced(String id) {}",
            "Orders", "public class Orders {\npublic Orders(AppEvents events) {}\n}",
            "AppModule", "@Module(providers = Orders.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.AppModule_Wiring").contains("new shop.Orders(dev.blackmarlin.events.AppEvents.of(c))"),
            c.generatedSource("shop.AppModule_Wiring"));
    }

    @Test
    void aListenerIsPublicAndNotStatic() {
        receipts("@OnEvent void send(OrderPlaced event) {}")
            .assertError("@OnEvent method Receipts.send must be public and not static");
        receipts("@OnEvent public static void send(OrderPlaced event) {}")
            .assertError("@OnEvent method Receipts.send must be public and not static");
    }

    @Test
    void aListenerReturnsNothing() {
        receipts("@OnEvent public String send(OrderPlaced event) { return \"\"; }")
            .assertError("@OnEvent method Receipts.send returns String, but nothing reads it. Make it return void");
    }

    @Test
    void aListenerTakesTheEventOnly() {
        receipts("@OnEvent public void send() {}")
            .assertError("Receipts.send is an @OnEvent listener, so it takes one parameter, the event: send(OrderPlaced event).");
        receipts("@OnEvent public void send(OrderPlaced placed, String extra) {}")
            .assertError("so it takes one parameter, the event: send(OrderPlaced placed). Inject anything else it needs into"
                + " the constructor of Receipts.");
    }

    @Test
    void theEventIsAPlainClass() {
        receipts("@OnEvent public void send(List<OrderPlaced> events) {}")
            .assertError("Receipts.send takes List<OrderPlaced>, but events are matched by their class");
        receipts("@OnEvent public void send(int count) {}").assertError("Receipts.send takes int, but events are matched by");
        receipts("@OnEvent public void send(Object event) {}")
            .assertError("Receipts.send takes Object, so it would run for every event the app emits");
    }

    @Test
    void listenersGoOnProvidersNotControllers() {
        compile("OrderPlaced", "public record OrderPlaced(String id) {}",
            "Admin", "@Controller(\"/admin\") @Public\npublic class Admin {\n@Get public String hi() { return \"hi\"; }\n"
                + "@OnEvent public void send(OrderPlaced event) {}\n}",
            "AppModule", "@Module(controllers = Admin.class)\npublic final class AppModule {}")
            .assertError("@OnEvent goes on a provider, not a controller");
    }

    @Test
    void aListenerClassNoModuleListsIsAWarning() {
        Compilation c = compile("OrderPlaced", "public record OrderPlaced(String id) {}",
            "Receipts", "public class Receipts {\n@OnEvent public void send(OrderPlaced event) {}\n}",
            "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        c.assertWarning("Receipts has @OnEvent methods but no @Module lists it in providers, so they never run");
    }
}
