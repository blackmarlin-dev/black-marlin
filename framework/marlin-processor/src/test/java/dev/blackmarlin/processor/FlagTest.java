package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Flag (ADR 0060): the interceptor it adds to a route, and the mistakes the build catches. */
class FlagTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.flags.Flag;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static Compilation checkout(String annotations, String body) {
        return compile("AppModule", "@Module(controllers = Checkout.class) public final class AppModule {}",
            "Checkout", annotations + " @Public @Controller(\"/checkout\")\npublic class Checkout {\n" + body + "\n}");
    }

    @Test
    void aFlaggedRouteGetsTheControllersFlagThenItsOwn() {
        Compilation c = checkout("@Flag(\"checkout-v2\")", """
            @Get("/plain") public String plain() { return ""; }
            @Get("/express") @Flag("express-pay") public String express() { return ""; }
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("\"/checkout/plain\", List.of(), List.of(new dev.blackmarlin.flags.FlagInterceptor(app, \"checkout-v2\")),"
            + " ctx -> {"), wiring);
        assertTrue(wiring.contains("\"/checkout/express\", List.of(), List.of(new dev.blackmarlin.flags.FlagInterceptor(app, \"checkout-v2\"),"
            + " new dev.blackmarlin.flags.FlagInterceptor(app, \"express-pay\")), ctx -> {"), wiring);
    }

    @Test
    void theNameIsAFlagName() {
        checkout("", "@Get(\"/x\") @Flag(\"New Checkout\") public String x() { return \"\"; }")
            .assertError("@Flag(\"New Checkout\") isn't a flag name. Use lower-case letters, digits, '-' and '_', such as"
                + " @Flag(\"new-checkout\").");
    }

    @Test
    void itGoesOnARouteOrAController() {
        compile("AppModule", "@Module(providers = Pricing.class) public final class AppModule {}",
            "Pricing", "public class Pricing {\n @Flag(\"pricing-v2\") public int price() { return 1; }\n}")
            .assertError("@Flag goes on a route method or a @Controller. In other methods, inject Flags and ask flags.on(\"pricing-v2\").");
        compile("AppModule", "@Module(providers = Pricing.class) public final class AppModule {}",
            "Pricing", "@Flag(\"pricing-v2\") public class Pricing {}")
            .assertError("@Flag on a class goes on a @Controller, where it covers each route. Add @Controller to Pricing, or ask"
                + " flags.on(...) in its methods.");
    }
}
