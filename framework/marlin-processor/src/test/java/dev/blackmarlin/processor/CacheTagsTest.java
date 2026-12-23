package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Reads and @Changes (ADR 0043): cache tags for the TypeScript client, checked by the build. */
class CacheTagsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        """;

    private static Compilation app(String classAnnotations, String controllerBody) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Orders.class) public final class AppModule {}");
        sources.put("shop.Orders", IMPORTS + "@Public @Controller(\"/orders\") " + classAnnotations + "\npublic class Orders {\n"
            + controllerBody + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void routesCarryTheirTagsAndAControllersTagsCoverTheRoutesTheyFit() {
        Compilation c = app("@Reads(\"orders\") @Changes(\"orders\")", """
                @Get public String list() { return ""; }
                @Get("/stock") @Reads("stock") public String stock() { return ""; }
                @Post("/checkout") @Changes({"stock", "orders"}) public String checkout() { return ""; }
            """);
        c.assertSucceeded();
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"path\":\"/orders\",\"handler\":\"shop.Orders#list\""), metadata);
        assertTrue(metadata.contains("\"reads\":[\"orders\"],\"changes\":[]"), "list reads the controller's tag: " + metadata);
        assertTrue(metadata.contains("\"reads\":[\"orders\",\"stock\"],\"changes\":[]"), metadata);
        assertTrue(metadata.contains("\"reads\":[],\"changes\":[\"orders\",\"stock\"]"), "checkout changes both, once each: " + metadata);
        assertTrue(c.warnings().stream().noneMatch(w -> w.contains("refreshes nothing")), String.valueOf(c.warnings()));
    }

    @Test
    void aChangedTagNobodyReadsIsAWarning() {
        Compilation c = app("", """
                @Get public String list() { return ""; }
                @Post @Changes("ordres") public String create() { return ""; }
            """);
        c.assertSucceeded();
        assertTrue(c.warnings().stream().anyMatch(w -> w.contains("@Changes(\"ordres\") on create refreshes nothing: no GET route here"
            + " has @Reads(\"ordres\").")), String.valueOf(c.warnings()));
    }

    @Test
    void readsBelongsOnGetRoutes() {
        app("", "@Post @Reads(\"orders\") public String create() { return \"\"; }")
            .assertError("@Reads on create has no effect: only GET answers are cached.", "Put @Changes on a route");
    }

    @Test
    void changesBelongsOnRoutesThatChangeData() {
        app("", "@Get @Changes(\"orders\") public String list() { return \"\"; }")
            .assertError("@Changes on list has no effect: a GET route doesn't change data", "or use @Reads");
    }

    @Test
    void tagsAreNamesWithoutSpaces() {
        app("", "@Get @Reads(\" orders\") public String list() { return \"\"; }")
            .assertError("@Reads has the tag \" orders\". Tags are letters, digits and . _ : -");
    }

    @Test
    void providersCanTellClientsWhatChanged() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(providers = Restock.class, controllers = Orders.class) public final class AppModule {}");
        sources.put("shop.Orders", IMPORTS + "@Public @Controller(\"/stock\")\npublic class Orders {\n"
            + "    @Get @Reads(\"stock\") public String level() { return \"\"; }\n}");
        sources.put("shop.Restock", IMPORTS + """
            public class Restock {
                private final dev.blackmarlin.core.http.LiveChanges live;
                public Restock(dev.blackmarlin.core.http.LiveChanges live) { this.live = live; }
                public void arrived() { live.publish("stock"); }
            }
            """);
        Compilation c = Compilation.compile(sources);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("dev.blackmarlin.core.http.LiveChanges"), wiring);
    }

    @Test
    void tagsGoOnRoutesOrControllers() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(providers = Stock.class) public final class AppModule {}");
        sources.put("shop.Stock", IMPORTS + "@Reads(\"stock\") public class Stock {}");
        Compilation.compile(sources).assertError("@Reads on a class goes on a @Controller, where it covers each route.");
    }
}
