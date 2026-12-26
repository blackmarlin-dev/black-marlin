package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A library is a jar of modules compiled with the processor (ADR 0056): an app compiled against
 * it, without its sources, wires and serves its modules like its own.
 */
class LibrariesTest {

    private static final String LIB_IMPORTS = """
        package lib.auth;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import java.time.Duration;
        """;

    private static final String APP_IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import lib.auth.AuthModule;
        import lib.auth.Tokens;
        """;

    private static Map<String, String> sources(String pkg, String imports, String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put(pkg + "." + namesAndCode[i], imports + namesAndCode[i + 1]);
        }
        return sources;
    }

    static Compilation library() {
        Compilation library = Compilation.compile(sources("lib.auth", LIB_IMPORTS,
            "AuthConfig", "@Config(\"auth\") public record AuthConfig(@Default(\"token\") String prefix, @Default(\"60s\") Duration ttl) {}",
            "Tokens", """
                public class Tokens {
                    private final AuthConfig config;
                    public Tokens(AuthConfig config) { this.config = config; }
                    public String issue(String who) { return config.prefix() + "-" + who; }
                }
                """,
            "TokensController", """
                @Controller("/auth")
                public class TokensController {
                    private final Tokens tokens;
                    public TokensController(Tokens tokens) { this.tokens = tokens; }
                    @Get("/tokens/{who}") @Public public String issue(@Param String who) { return tokens.issue(who); }
                    @Get("/me") @Authenticated public String me() { return "me"; }
                }
                """,
            "Signer", "public class Signer { public String sign(String value) { return value + \".signed\"; } }",
            "AuthModule", """
                @Module(providers = {Tokens.class, Signer.class}, controllers = TokensController.class, exports = Tokens.class)
                public final class AuthModule {}
                """));
        library.assertSucceeded();
        return library;
    }

    static Compilation app(Compilation library) {
        Compilation app = Compilation.compileAgainst(library, sources("shop", APP_IMPORTS,
            "Greetings", """
                @Controller("/greetings")
                @Public
                public class Greetings {
                    private final Tokens tokens;
                    public Greetings(Tokens tokens) { this.tokens = tokens; }
                    @Get("/{name}") public String greet(@Param String name) { return "hello " + tokens.issue(name); }
                }
                """,
            "Users", """
                public class Users implements dev.blackmarlin.core.access.Authenticator {
                    public java.util.Optional<dev.blackmarlin.core.access.Principal> authenticate(dev.blackmarlin.core.http.Context ctx) {
                        return ctx.header("X-User").map(dev.blackmarlin.core.access.Principal::of);
                    }
                }
                """,
            "AppModule", """
                @Module(imports = AuthModule.class, providers = Users.class, controllers = Greetings.class)
                public final class AppModule {}
                """));
        app.assertSucceeded();
        return app;
    }

    @Test
    void anAppWiresAndServesAModuleFromALibraryJar() throws Exception {
        Compilation app = app(library());
        assertTrue(app.generatedSource("shop.AppModule_Wiring").contains("new lib.auth.AuthModule_Wiring()"),
            app.generatedSource("shop.AppModule_Wiring"));

        RunningApp running = Marlin.create(app.load("shop.AppModule"), "--marlin.server.port=0",
            "--marlin.server.host=127.0.0.1", "--marlin.server.engine=jdk", "--auth.prefix=t").listen();
        try {
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> own = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/greetings/ada")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, own.statusCode(), own.body());
            assertEquals("\"hello t-ada\"", own.body(), "the app's controller uses the library's exported provider and config");

            HttpResponse<String> lib = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/auth/tokens/bob")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, lib.statusCode(), lib.body());
            assertEquals("\"t-bob\"", lib.body(), "the library's own controller serves");

            HttpResponse<String> locked = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/auth/me")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(401, locked.statusCode(), "the library's access rules hold: " + locked.body());
            HttpResponse<String> signedIn = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/auth/me"))
                .header("X-User", "ada").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, signedIn.statusCode(), "the app's authenticator signs callers in for the library: " + signedIn.body());
        } finally {
            running.stop();
        }
    }

    @Test
    void aProviderTheLibraryDoesntExportStaysPrivateToIt() {
        Compilation app = Compilation.compileAgainst(library(), sources("shop", APP_IMPORTS,
            "Checkout", """
                public class Checkout {
                    public Checkout(lib.auth.Signer signer) {}
                }
                """,
            "AppModule", "@Module(imports = AuthModule.class, providers = Checkout.class) public final class AppModule {}"));
        app.assertError("Checkout needs Signer", "none of its imports export it");
    }

    @Test
    void theAppsMetadataCarriesItsLibrariesOnceEachThroughOtherLibraries() {
        Compilation auth = library();
        Compilation billing = Compilation.compileAgainst(auth, sources("lib.billing", """
                package lib.billing;

                import dev.blackmarlin.annotations.*;
                import dev.blackmarlin.annotations.Module;
                import lib.auth.AuthModule;
                """,
            "Invoices", """
                @Controller("/invoices")
                @Public
                public class Invoices {
                    @Get public String list() { return "[]"; }
                }
                """,
            "BillingModule", "@Module(imports = AuthModule.class, controllers = Invoices.class) public final class BillingModule {}"));
        billing.assertSucceeded();
        assertTrue(billing.resource("META-INF/marlin/marlin-metadata.json").contains("/auth/tokens/{who}"),
            "a library compiled against another carries it too");
        assertEquals("lib/billing/BillingModule.marlin.json\n", billing.resource("lib/billing/BillingModule.marlin"));

        // From jars, as published libraries arrive: javac sees a jar's resources only in package folders.
        Compilation app = Compilation.compileAgainstJars(billing, sources("shop", """
                package shop;

                import dev.blackmarlin.annotations.*;
                import dev.blackmarlin.annotations.Module;
                import lib.billing.BillingModule;
                """,
            "Greetings", "@Controller(\"/greetings\") @Public public class Greetings { @Get public String hi() { return \"hi\"; } }",
            "AppModule", "@Module(imports = BillingModule.class, controllers = Greetings.class) public final class AppModule {}"));
        app.assertSucceeded();
        assertTrue(app.warnings().isEmpty(), app.warnings().toString());
        String metadata = app.resource("META-INF/marlin/marlin-metadata.json");
        int libraries = metadata.indexOf("\"libraries\": [");
        assertTrue(libraries > 0, metadata);
        String own = metadata.substring(0, libraries);
        String libs = metadata.substring(libraries);
        assertTrue(own.contains("/greetings") && !own.contains("/invoices"), "the app's own routes stay its own: " + own);
        assertTrue(libs.contains("/invoices") && libs.contains("/auth/tokens/{who}"), libs);
        assertEquals(libs.indexOf("lib.auth.AuthModule_Wiring"), libs.lastIndexOf("lib.auth.AuthModule_Wiring"),
            "auth is embedded once, not again inside billing: " + libs);
        assertTrue(app.resource("shop/AppModule.marlin.json").startsWith("{"));
    }

    @Test
    void aModuleThatFailsACheckIsntTakenForALibrary() {
        Compilation app = Compilation.compile(Map.of(
            "shop.Orders", """
                package shop;
                import dev.blackmarlin.annotations.*;
                @Controller("/orders")
                public class Orders {
                    @Get public String list() { return "none"; }
                }
                """,
            "shop.OrdersModule", """
                package shop;
                import dev.blackmarlin.annotations.Module;
                @Module(controllers = Orders.class)
                public final class OrdersModule {}
                """,
            "shop.AppModule", """
                package shop;
                import dev.blackmarlin.annotations.Module;
                @Module(imports = OrdersModule.class)
                public final class AppModule {}
                """));
        app.assertError("Orders.list");
        assertTrue(app.warnings().stream().noneMatch(w -> w.contains("comes from a library")), app.warnings().toString());
    }
}
