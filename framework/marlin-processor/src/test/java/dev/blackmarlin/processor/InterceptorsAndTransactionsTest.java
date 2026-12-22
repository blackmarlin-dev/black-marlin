package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @UseInterceptors, @Idempotent, @RateLimit and @Transactional, including every build error they add. */
class InterceptorsAndTransactionsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.async.Promise;
        import dev.blackmarlin.core.http.Interceptor;
        import dev.blackmarlin.core.http.Invocation;
        import dev.blackmarlin.core.tx.Transactions;
        import java.io.IOException;
        import java.util.*;
        """;

    /** A Transactions provider that counts the transactions it opens. */
    private static final String FAKE_TX = """
        public class FakeTx implements Transactions {
            public int opened;
            public int depth;
            public int deepest;
            public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X {
                if (depth++ == 0) {
                    opened++;
                }
                deepest = Math.max(deepest, depth);
                try {
                    return work.run();
                } finally {
                    depth--;
                }
            }
        }
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** An app whose controller {@code Api} has {@code body}; the module provides Timing and FakeTx. */
    private static Compilation api(String body, String... extra) {
        String[] base = {
            "AppModule", "@Module(providers = {Timing.class, FakeTx.class}, controllers = Api.class)"
                + " public final class AppModule {}",
            "Timing", "public class Timing implements Interceptor {\n"
                + "    public Object intercept(Invocation i) throws Exception { return i.proceed(); }\n}",
            "FakeTx", FAKE_TX,
            "Api", "@dev.blackmarlin.annotations.Public @Controller(\"/api\")\npublic class Api {\n" + body + "\n}",
        };
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return compile(all);
    }

    // ------------------------------------------------------------------ interceptors and @Idempotent

    @Nested
    class GeneratedRoutes {

        private final Compilation compilation = api("""
                @Post("/payments")
                @Idempotent
                @UseInterceptors(Timing.class)
                public String pay() { return "ok"; }

                @Put("/payments/{id}")
                @Idempotent(required = false, ttl = "PT15M")
                public void update(@Param String id) {}

                @Get("/payments")
                public List<String> list() { return List.of(); }
                """);

        @Test
        void interceptorsAreAddedToTheRouteWithIdempotencyFirst() {
            compilation.assertSucceeded();
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("app.route(HttpMethod.POST, \"/api/payments\", List.of(), List.of(new"
                + " dev.blackmarlin.core.http.IdempotencyInterceptor(app::idempotencyStore, true,"
                + " java.time.Duration.parse(\"PT24H\")), timing), ctx -> {"), wiring);
            assertTrue(wiring.contains("app::idempotencyStore, false, java.time.Duration.parse(\"PT15M\"))), ctx -> {"),
                wiring);
            assertTrue(wiring.contains("app.route(HttpMethod.GET, \"/api/payments\", List.of(), ctx -> {"),
                "routes without interceptors keep the short form:\n" + wiring);
        }

        @Test
        void metadataListsInterceptorsAndIdempotency() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"interceptors\":[\"shop.Timing\"],\"idempotent\":{\"required\":true,\"ttl\":\"PT24H\"}"),
                metadata);
            assertTrue(metadata.contains("\"interceptors\":[],\"idempotent\":null"), metadata);
        }
    }

    @Test
    void anInterceptorMustImplementInterceptor() {
        api("@UseInterceptors(FakeTx.class) @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("FakeTx is used in @UseInterceptors but doesn't implement Interceptor. Add `implements"
                + " Interceptor` to it.");
    }

    @Test
    void anInterceptorMustBeAProvider() {
        api("@UseInterceptors(Audit.class) @Get(\"/x\") public String x() { return \"\"; }",
            "Audit", "public class Audit implements Interceptor {\n"
                + "    public Object intercept(Invocation i) throws Exception { return i.proceed(); }\n}")
            .assertError("Interceptor Audit isn't available in AppModule. Add it to providers, or import a module"
                + " that exports it.");
    }

    @Test
    void idempotentOnGetIsAnError() {
        api("@Idempotent @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("@Idempotent on a GET route does nothing: GET is already safe to repeat. Remove it, or use it"
                + " on a @Post, @Put, @Patch or @Delete route.");
    }

    @Test
    void idempotentNeedsAPositiveDuration() {
        api("@Idempotent(ttl = \"24 hours\") @Post(\"/x\") public String x() { return \"\"; }")
            .assertError("@Idempotent(ttl = \"24 hours\") isn't a positive ISO-8601 duration. Use a value such as PT24H"
                + " or PT15M.");
        api("@Idempotent(ttl = \"PT0S\") @Post(\"/x\") public String x() { return \"\"; }")
            .assertError("isn't a positive ISO-8601 duration");
    }

    @Test
    void idempotentGoesOnRouteMethods() {
        api("public Api() {}", "Helper", "public class Helper {\n    @Idempotent public void run() {}\n}")
            .assertError("@Idempotent goes on a route method. Add @Post, @Put, @Patch or @Delete to run, or remove"
                + " @Idempotent.");
    }

    // ------------------------------------------------------------------ @RateLimit

    @Nested
    class RateLimits {

        private final Compilation compilation = compile(
            "AppModule", "@Module(providers = Timing.class, controllers = {Api.class, Admin.class}) public final class AppModule {}",
            "Timing", "public class Timing implements Interceptor {\n"
                + "    public Object intercept(Invocation i) throws Exception { return i.proceed(); }\n}",
            "Api", """
                @Public @Controller("/api")
                public class Api {
                    @Post("/sign-in")
                    @Idempotent
                    @RateLimit(requests = 5, per = "PT1M", by = RateLimit.By.IP)
                    @UseInterceptors(Timing.class)
                    public String signIn() { return "ok"; }

                    @Get("/open")
                    public String open() { return "ok"; }
                }
                """,
            "Admin", """
                @Public @Controller("/admin")
                @RateLimit(requests = 100, per = "PT1H")
                public class Admin {
                    @Get("/report")
                    public String report() { return "ok"; }

                    @Delete("/cache")
                    @RateLimit(requests = 1, per = "PT10S", by = RateLimit.By.ROUTE)
                    public void clear() {}
                }
                """);

        @Test
        void theRateLimitComesFirstOnTheRoute() {
            compilation.assertSucceeded();
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("List.of(new dev.blackmarlin.core.http.RateLimitInterceptor(app::rateLimitStore, 5,"
                + " java.time.Duration.ofMillis(60000L), dev.blackmarlin.core.http.RateLimitInterceptor.By.IP), new"
                + " dev.blackmarlin.core.http.IdempotencyInterceptor("), wiring);
        }

        @Test
        void aControllerLimitAppliesToRoutesWithoutTheirOwn() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("(app::rateLimitStore, 100, java.time.Duration.ofMillis(3600000L),"
                + " dev.blackmarlin.core.http.RateLimitInterceptor.By.CALLER)"), wiring);
            assertTrue(wiring.contains("(app::rateLimitStore, 1, java.time.Duration.ofMillis(10000L),"
                + " dev.blackmarlin.core.http.RateLimitInterceptor.By.ROUTE)"), wiring);
            assertTrue(wiring.contains("app.route(HttpMethod.GET, \"/api/open\", List.of(), ctx -> {"), wiring);
        }

        @Test
        void metadataDescribesTheLimit() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"rateLimit\":{\"requests\":5,\"per\":\"PT1M\",\"by\":\"IP\"}"), metadata);
            assertTrue(metadata.contains("\"rateLimit\":{\"requests\":100,\"per\":\"PT1H\",\"by\":\"CALLER\"}"), metadata);
            assertTrue(metadata.contains("\"rateLimit\":null"), metadata);
        }
    }

    // ------------------------------------------------------------------ @QueryBudget

    @Test
    void aQueryBudgetIsTheOutermostInterceptor() {
        Compilation c = compile(
            "AppModule", "@Module(controllers = {Api.class, Admin.class}) public final class AppModule {}",
            "Api", """
                @Public @Controller("/api")
                public class Api {
                    @Get("/orders")
                    @QueryBudget(3)
                    @RateLimit(requests = 5, per = "PT1M")
                    public String orders() { return "ok"; }
                }
                """,
            "Admin", """
                @Public @Controller("/admin") @QueryBudget(10)
                public class Admin {
                    @Get("/report") public String report() { return "ok"; }
                }
                """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("List.of(new dev.blackmarlin.core.http.QueryBudgetInterceptor(3, \"GET /api/orders\"), new"
            + " dev.blackmarlin.core.http.RateLimitInterceptor("), wiring);
        assertTrue(wiring.contains("new dev.blackmarlin.core.http.QueryBudgetInterceptor(10, \"GET /admin/report\")"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"queryBudget\":3"), metadata);
        assertTrue(metadata.contains("\"queryBudget\":10"), metadata);
    }

    @Test
    void aQueryBudgetAllowsAtLeastOneStatement() {
        api("@QueryBudget(0) @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("@QueryBudget(0) allows no SQL at all. Use 1 or more, or remove @QueryBudget from a route that needs"
                + " no database.");
    }

    @Test
    void aQueryBudgetGoesOnRoutesOrControllers() {
        api("public Api() {}", "Helper", "public class Helper {\n    @QueryBudget(2) public void run() {}\n}")
            .assertError("@QueryBudget goes on a route method, an rpc method or a @Controller. Add @Get, @Post, @Put, @Patch or @Delete to"
                + " run, or remove @QueryBudget.");
        compile("AppModule", "@Module public final class AppModule {}",
            "Helper", "@QueryBudget(2) public class Helper {}")
            .assertError("@QueryBudget on a class goes on a @Controller or a @GrpcService, where it limits each route or rpc.");
    }

    @Test
    void rateLimitNeedsAtLeastOneRequest() {
        api("@RateLimit(requests = 0, per = \"PT1M\") @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("@RateLimit(requests = 0) allows nothing. Use 1 or more, or remove @RateLimit.");
    }

    @Test
    void rateLimitNeedsAnIsoDurationOfASecondOrMore() {
        api("@RateLimit(requests = 5, per = \"1 minute\") @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("@RateLimit(per = \"1 minute\") isn't an ISO-8601 duration. Use a value such as PT1M, PT15M or PT1H.");
        api("@RateLimit(requests = 5, per = \"PT0.5S\") @Get(\"/x\") public String x() { return \"\"; }")
            .assertError("@RateLimit(per = \"PT0.5S\") is shorter than a second. Use PT1S or longer, such as PT1M.");
    }

    @Test
    void aBadControllerLimitNamesTheController() {
        compile("AppModule", "@Module(controllers = Api.class) public final class AppModule {}",
            "Api", "@Public @Controller(\"/api\") @RateLimit(requests = 0, per = \"PT1M\")\n"
                + "public class Api {\n    @Get(\"/x\") public String x() { return \"\"; }\n}")
            .assertError("@RateLimit(requests = 0) (from Api) allows nothing.");
    }

    @Test
    void rateLimitGoesOnRoutesOrControllers() {
        api("public Api() {}", "Helper", "public class Helper {\n    @RateLimit(requests = 1, per = \"PT1M\") public void run() {}\n}")
            .assertError("@RateLimit goes on a route method, an rpc method or a @Controller. Add @Get, @Post, @Put, @Patch or @Delete to"
                + " run, or remove @RateLimit.");
        api("public Api() {}", "Helper", "@RateLimit(requests = 1, per = \"PT1M\") public class Helper {}")
            .assertError("@RateLimit on a class goes on a @Controller or a @GrpcService, where it limits each route or rpc."
                + " Add @Controller to Helper, or put @RateLimit on its route methods.");
    }

    // ------------------------------------------------------------------ @Transactional

    private static final String SERVICE_MODULE =
        "@Module(providers = {FakeTx.class, Ledger.class, Payments.class}) public final class AppModule {}";
    private static final String LEDGER = "public class Ledger { public final List<String> lines = new ArrayList<>(); }";

    private static Compilation service(String paymentsClass) {
        return compile("AppModule", SERVICE_MODULE, "FakeTx", FAKE_TX, "Ledger", LEDGER, "Payments", paymentsClass);
    }

    @Nested
    class GeneratedSubclass {

        private final Compilation compilation = service("""
            public class Payments {
                private final Ledger ledger;

                public Payments(Ledger ledger) {
                    this.ledger = ledger;
                }

                @Transactional
                public String transfer(String from, String to, int amount) {
                    debit(from, amount);
                    ledger.lines.add("credit " + to);
                    return from + "->" + to;
                }

                @Transactional
                void debit(String account, int amount) {
                    ledger.lines.add("debit " + account);
                }

                @Transactional
                public <T extends Comparable<T>> T max(T a, T b) throws IOException {
                    return a.compareTo(b) >= 0 ? a : b;
                }

                @Transactional
                public int total(int... amounts) {
                    return Arrays.stream(amounts).sum();
                }

                public String plain() {
                    return "no transaction";
                }
            }
            """);

        @Test
        void theWiringCreatesTheSubclassWithTheTransactionsProvider() {
            compilation.assertSucceeded();
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("var payments = c.provide(shop.Payments.class, () -> new shop.Payments_Transactional(ledger,"
                + " c.resolve(dev.blackmarlin.core.tx.Transactions.class, fakeTx)));"), wiring);
        }

        @Test
        void theSubclassOverridesOnlyTransactionalMethods() {
            String source = compilation.generatedSource("shop.Payments_Transactional");
            assertTrue(source.contains("public final class Payments_Transactional extends shop.Payments {"), source);
            assertTrue(source.contains("""
                    @Override
                    public java.lang.String transfer(java.lang.String from, java.lang.String to, int amount) {
                        return this.transactions.inTransaction(() -> super.transfer(from, to, amount));
                    }
                """), source);
            assertTrue(source.contains("""
                    @Override
                    void debit(java.lang.String account, int amount) {
                        this.transactions.inTransaction(() -> {
                            super.debit(account, amount);
                            return null;
                        });
                    }
                """), source);
            assertTrue(source.contains("public <T extends java.lang.Comparable<T>> T max(T a, T b) throws java.io.IOException {"),
                source);
            assertTrue(source.contains("public int total(int... amounts) {"), source);
            assertFalse(source.contains("plain"), source);
        }

        @Test
        void callsRunInOneTransactionAndInnerCallsJoinIt() throws Exception {
            Class<?> txClass = compilation.load("shop.FakeTx");
            Class<?> ledgerClass = compilation.load("shop.Ledger");
            Object tx = txClass.getConstructor().newInstance();
            Object ledger = ledgerClass.getConstructor().newInstance();
            Class<?> subclass = compilation.load("shop.Payments_Transactional");
            Object payments = subclass.getConstructor(ledgerClass, compilation.load("dev.blackmarlin.core.tx.Transactions"))
                .newInstance(ledger, tx);

            Object result = subclass.getMethod("transfer", String.class, String.class, int.class)
                .invoke(payments, "ada", "bob", 5);

            assertEquals("ada->bob", result);
            assertEquals(1, txClass.getField("opened").get(tx), "one transaction for the outer call");
            assertEquals(2, txClass.getField("deepest").get(tx), "debit() went through the override and joined it");
            assertEquals(java.util.List.of("debit ada", "credit bob"), ledgerClass.getField("lines").get(ledger));
            subclass.getMethod("plain").invoke(payments);
            assertEquals(1, txClass.getField("opened").get(tx), "methods without @Transactional open none");
        }
    }

    @Test
    void aClassLevelAnnotationCoversPublicMethods() {
        Compilation compilation = service("""
            @Transactional
            public class Payments {
                public Payments(Ledger ledger) {}
                public void pay() {}
                void internal() {}
                public static Payments create() { return null; }
            }
            """);
        compilation.assertSucceeded();
        String source = compilation.generatedSource("shop.Payments_Transactional");
        assertTrue(source.contains("public void pay()"), source);
        assertFalse(source.contains("void internal(") || source.contains("Payments create("), source);
    }

    @Test
    void aTransactionalClassCantBeFinal() {
        service("@Transactional public final class Payments { public Payments(Ledger l) {} public void pay() {} }")
            .assertError("Payments uses @Transactional, so it can't be final: Black Marlin adds transactions in a generated"
                + " subclass. Remove final from Payments.");
    }

    @Test
    void transactionalMethodsMustBeOverridable() {
        service("public class Payments { public Payments(Ledger l) {} @Transactional public final void pay() {} }")
            .assertError("@Transactional method pay can't be final: transactions are added by overriding it. Remove final.");
        service("public class Payments { public Payments(Ledger l) {} @Transactional private void pay() {} }")
            .assertError("@Transactional method pay can't be private: transactions are added by overriding it. Make it"
                + " package-private or public.");
        service("public class Payments { public Payments(Ledger l) {} @Transactional public static void pay() {} }")
            .assertError("@Transactional method pay can't be static: transactions are added by overriding it. Make it an"
                + " instance method.");
        service("@Transactional public class Payments { public Payments(Ledger l) {} public final void pay() {} }")
            .assertError("pay (public in @Transactional class Payments) can't be final");
    }

    @Test
    void asyncTransactionalMethodsAreAnError() {
        service("public class Payments { public Payments(Ledger l) {}"
            + " @Transactional public Promise<String> pay() { return Promise.resolve(\"\"); } }")
            .assertError("@Transactional method pay returns Promise, so the transaction would end before the async work"
                + " runs. Return the value directly, and call pay inside async(...) where you need it to run in the"
                + " background.");
    }

    @Test
    void severalCheckedExceptionsAreAnError() {
        service("public class Payments { public Payments(Ledger l) {}"
            + " @Transactional public void pay() throws IOException, InterruptedException {} }")
            .assertError("@Transactional method pay declares several checked exceptions (IOException,"
                + " InterruptedException). Transactional methods can declare one: use a common supertype or wrap the"
                + " others.");
    }

    @Test
    void genericTransactionalClassesAreNotSupported() {
        compile("AppModule", "@Module(providers = {FakeTx.class, Box.class}) public final class AppModule {}",
            "FakeTx", FAKE_TX, "Box", "public class Box<T> { public Box() {} @Transactional public void put() {} }")
            .assertError("@Transactional on the generic class Box isn't supported yet. Move the transactional methods"
                + " to a class without type parameters.");
    }

    @Test
    void aProvidesMethodCantCreateATransactionalClass() {
        compile("AppModule", """
                @Module(providers = FakeTx.class)
                public final class AppModule {
                    @Provides static Payments payments() { return new Payments(); }
                }
                """,
            "FakeTx", FAKE_TX,
            "Payments", "public class Payments { public Payments() {} @Transactional public void pay() {} }")
            .assertError("Payments uses @Transactional, but @Provides method payments creates it, so Black Marlin can't"
                + " add transactions to it. List Payments in providers instead.");
    }

    @Test
    void transactionalNeedsATransactionsProvider() {
        compile("AppModule", "@Module(providers = {Ledger.class, Payments.class}) public final class AppModule {}",
            "Ledger", LEDGER,
            "Payments", "public class Payments { public Payments(Ledger l) {} @Transactional public void pay() {} }")
            .assertError("Payments uses @Transactional, so it needs a Transactions provider such as Db or Mongo, but"
                + " AppModule doesn't provide one and none of its imports export one. Import the module that provides it"
                + " (marlin add postgres or marlin add mongo writes one).");
    }

    @Test
    void anImportedTransactionsProviderIsFound() {
        Compilation compilation = compile(
            "DataModule", "@Module(providers = FakeTx.class, exports = FakeTx.class) public final class DataModule {}",
            "AppModule", "@Module(imports = DataModule.class, providers = Payments.class) public final class AppModule {}",
            "FakeTx", FAKE_TX,
            "Payments", "public class Payments { public Payments() {} @Transactional public void pay() {} }");
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("shop.AppModule_Wiring")
            .contains("new shop.Payments_Transactional(c.resolve(dev.blackmarlin.core.tx.Transactions.class,"
                + " c.get(shop.FakeTx.class)))"));
    }

    @Test
    void twoProvidersOfAnInterfaceAreAmbiguous() {
        compile("AppModule", "@Module(providers = {FakeTx.class, OtherTx.class, Payments.class})"
                + " public final class AppModule {}",
            "FakeTx", FAKE_TX,
            "OtherTx", FAKE_TX.replace("FakeTx", "OtherTx"),
            "Payments", "public class Payments { public Payments() {} @Transactional public void pay() {} }")
            .assertError("Payments uses @Transactional and can see FakeTx and OtherTx. Name the one its transactions run"
                + " on: @Transactional(FakeTx.class) or @Transactional(OtherTx.class).");
    }

    @Test
    void anInterfaceIsInjectedFromItsOnlyProvider() {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = {StripeGateway.class, Checkout.class}) public final class AppModule {}",
            "Gateway", "public interface Gateway { String charge(); }",
            "StripeGateway", "public class StripeGateway implements Gateway { public StripeGateway() {}"
                + " public String charge() { return \"ok\"; } }",
            "Checkout", "public class Checkout { public Checkout(Gateway gateway) {} }");
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("shop.AppModule_Wiring")
            .contains("var checkout = c.provide(shop.Checkout.class, () -> new shop.Checkout(c.resolve(shop.Gateway.class,"
                + " stripeGateway)));"));
    }

    @Test
    void testsCanOverrideAProviderOrTheInterfaceItsInjectedAs() throws Exception {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = {StripeGateway.class, Checkout.class}) public final class AppModule {}",
            "Gateway", "public interface Gateway { String charge(); }",
            "StripeGateway", "public class StripeGateway implements Gateway { public StripeGateway() {}"
                + " public String charge() { return \"stripe\"; } }",
            "FakeGateway", "public class FakeGateway implements Gateway { public String charge() { return \"fake\"; } }",
            "Checkout", "public class Checkout { public final Gateway gateway;"
                + " public Checkout(Gateway gateway) { this.gateway = gateway; } }");
        compilation.assertSucceeded();
        Class<?> root = compilation.load("shop.AppModule");
        Class<?> gateway = compilation.load("shop.Gateway");
        Class<?> checkout = compilation.load("shop.Checkout");
        Object fake = compilation.load("shop.FakeGateway").getConstructor().newInstance();

        var app = dev.blackmarlin.core.Marlin.create(root,
            a -> a.container().override(cast(gateway), fake), "--marlin.server.port=0");
        Object injected = checkout.getField("gateway").get(app.container().get(checkout));
        assertEquals("fake", gateway.getMethod("charge").invoke(injected));
        assertTrue(app.container().unusedOverrides().isEmpty());

        Class<?> stripe = compilation.load("shop.StripeGateway");
        Object ownStripe = stripe.getConstructor().newInstance();
        var app2 = dev.blackmarlin.core.Marlin.create(root, a -> a.container().override(cast(stripe), ownStripe),
            "--marlin.server.port=0");
        assertTrue(app2.container().get(stripe) == ownStripe, "overriding the class listed in providers replaces it");
        assertEquals("stripe", gateway.getMethod("charge").invoke(checkout.getField("gateway").get(app2.container().get(checkout))));
    }

    @SuppressWarnings("unchecked")
    private static Class<Object> cast(Class<?> type) {
        return (Class<Object>) type;
    }

    @Test
    void aTransactionalClassOutsideAnyModuleIsAWarning() {
        Compilation compilation = compile(
            "AppModule", "@Module public final class AppModule {}",
            "Orphan", "public class Orphan { @Transactional public void pay() {} }");
        compilation.assertSucceeded();
        compilation.assertWarning("Orphan uses @Transactional but no @Module lists it in providers or controllers, so"
            + " its methods run without a transaction.");
    }
}
