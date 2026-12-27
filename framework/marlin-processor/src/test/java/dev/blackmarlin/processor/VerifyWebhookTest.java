package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @VerifyWebhook (ADR 0060): the interceptor it adds to a route, and the mistakes the build catches. */
class VerifyWebhookTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.webhooks.VerifyWebhook;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A controller {@code Hooks} with {@code annotations} on the class and {@code body}. */
    private static Compilation hooks(String annotations, String body) {
        return compile("AppModule", "@Module(controllers = Hooks.class) public final class AppModule {}",
            "Hooks", annotations + " @Controller(\"/hooks\")\npublic class Hooks {\n" + body + "\n}");
    }

    @Test
    void theRouteChecksTheSignatureBeforeItsOtherInterceptors() {
        Compilation c = hooks("@Public", """
            @Post("/stripe") @VerifyWebhook("stripe") @Idempotent(required = false) public void stripe() {}
            @Post("/other") public void other() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("app.route(HttpMethod.POST, \"/hooks/stripe\", List.of(), List.of(new"
            + " dev.blackmarlin.webhooks.VerifyWebhookInterceptor(app, \"stripe\"), new dev.blackmarlin.core.http.IdempotencyInterceptor("),
            wiring);
        assertTrue(wiring.contains("app.route(HttpMethod.POST, \"/hooks/other\", List.of(), ctx -> {"), wiring);
    }

    @Test
    void onAControllerItChecksEveryRoute() {
        Compilation c = hooks("@Public @VerifyWebhook(\"github\")", """
            @Post("/push") public void push() {}
            @Post("/issues") public void issues() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("\"/hooks/push\", List.of(), List.of(new dev.blackmarlin.webhooks.VerifyWebhookInterceptor(app,"
            + " \"github\")), ctx -> {"), wiring);
        assertTrue(wiring.contains("\"/hooks/issues\", List.of(), List.of(new dev.blackmarlin.webhooks.VerifyWebhookInterceptor(app,"
            + " \"github\")), ctx -> {"), wiring);
    }

    @Test
    void aWebhookRouteIsPublic() {
        hooks("", "@Authenticated @Post(\"/stripe\") @VerifyWebhook(\"stripe\") public void stripe() {}")
            .assertError("@VerifyWebhook(\"stripe\") is on Hooks.stripe, which callers must sign in to, but webhook senders don't sign"
                + " in: it would answer 401 before the signature is checked. Add @Public to the route; the signature proves the sender.");
    }

    @Test
    void aWebhookRouteWithoutAccessIsToldToBePublic() {
        hooks("", "@Post(\"/github\") @VerifyWebhook(\"github\") public void github() {}")
            .assertError("POST /hooks/github (Hooks.github) receives webhooks, and their senders don't sign in. Add @Public to the"
                + " route or to Hooks; @VerifyWebhook checks the signature, which proves the sender.");
    }

    @Test
    void theNameIsASettingsKey() {
        hooks("@Public", "@Post(\"/x\") @VerifyWebhook(\"Stripe Live\") public void x() {}")
            .assertError("@VerifyWebhook(\"Stripe Live\") names its settings under marlin.webhooks.incoming: use lower-case letters,"
                + " digits, '-' and '_', such as @VerifyWebhook(\"stripe\").");
    }

    @Test
    void itGoesOnARouteOrAController() {
        compile("AppModule", "@Module(providers = Billing.class) public final class AppModule {}",
            "Billing", "public class Billing {\n @VerifyWebhook(\"stripe\") public void paid() {}\n}")
            .assertError("@VerifyWebhook goes on a route method or a @Controller. Add @Post to paid, or remove @VerifyWebhook.");
        compile("AppModule", "@Module(providers = Billing.class) public final class AppModule {}",
            "Billing", "@VerifyWebhook(\"stripe\") public class Billing {}")
            .assertError("@VerifyWebhook on a class goes on a @Controller, where it checks each route. Add @Controller to Billing, or"
                + " put @VerifyWebhook on its route methods.");
    }
}
