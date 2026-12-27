package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Every compile-time check the processor makes has a test that fails the build and checks that the
 * message names the fix. A valid app must compile, including the generated wiring.
 */
class MarlinProcessorTest {

    private static final String IMPORTS = """
        package app;

        import dev.blackmarlin.annotations.Body;
        import dev.blackmarlin.annotations.Controller;
        import dev.blackmarlin.annotations.Get;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.annotations.Param;
        import dev.blackmarlin.annotations.Post;
        import dev.blackmarlin.annotations.Provides;
        import dev.blackmarlin.annotations.Query;
        import dev.blackmarlin.annotations.Status;
        import dev.blackmarlin.annotations.UseGuards;
        import dev.blackmarlin.core.http.Context;
        import dev.blackmarlin.core.http.Guard;
        import java.util.List;
        """;

    /** Builds a set of sources in package {@code app}, each with the shared imports. */
    private static Map<String, String> app(String... nameAndBody) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < nameAndBody.length; i += 2) {
            sources.put("app." + nameAndBody[i], IMPORTS + "\n" + nameAndBody[i + 1]);
        }
        return sources;
    }

    private static Compilation compile(String... nameAndBody) {
        return Compilation.compile(app(nameAndBody));
    }

    // ------------------------------------------------------------------ a valid app

    @Nested
    class ValidApp {

        private final Compilation compilation = compile(
            "UsersModule", """
                @Module(imports = AuthModule.class, controllers = UsersController.class,
                        providers = {UsersService.class, UsersRepository.class}, exports = UsersService.class)
                public final class UsersModule {}
                """,
            "AuthModule", """
                @Module(providers = ApiKeyGuard.class, exports = ApiKeyGuard.class)
                public final class AuthModule {
                    @Provides
                    static Clock clock() { return new Clock(); }
                }
                """,
            "Clock", "public class Clock {}",
            "ApiKeyGuard", """
                public class ApiKeyGuard implements Guard {
                    public ApiKeyGuard(Clock clock) {}
                    public boolean canActivate(Context ctx) { return true; }
                }
                """,
            "UsersRepository", "public class UsersRepository { public UsersRepository() {} }",
            "UsersService", """
                public class UsersService {
                    public UsersService(UsersRepository repository) {}
                    public User promote(String id, Role role) { return new User(id, role.name()); }
                    public static UsersService none() { return null; }
                    User hidden() { return null; }
                }
                """,
            "Role", "public enum Role { MEMBER, OWNER }",
            "User", "public record User(String id, String name) {}",
            "Invite", "public sealed interface Invite permits Invite.Sent, Invite.Waitlisted {"
                + " record Sent(String email) implements Invite {} record Waitlisted(int position) implements Invite {} }",
            "UsersController", """
                @dev.blackmarlin.annotations.Public
                @Controller("/users")
                public class UsersController {
                    public UsersController(UsersService users) {}

                    @Get("/{id}")
                    public User findOne(@Param String id) { return new User(id, "Ada"); }

                    @Post("/{id}/invite")
                    public Invite invite(@Param String id) { return new Invite.Sent(id); }

                    @Get
                    public List<User> search(@Query("name") String name) { return List.of(); }

                    @Post
                    @Status(201)
                    @UseGuards(ApiKeyGuard.class)
                    public User create(@Body User user, Context ctx) { return user; }
                }
                """);

        @Test
        void compilesTheGeneratedWiring() {
            compilation.assertSucceeded();
            assertTrue(compilation.hasClass("app.UsersModule_Wiring"));
            assertTrue(compilation.hasClass("app.AuthModule_Wiring"));
        }

        @Test
        void wiresProvidersInDependencyOrder() {
            String wiring = compilation.generatedSource("app.UsersModule_Wiring");
            int repository = wiring.indexOf("new app.UsersRepository(");
            int service = wiring.indexOf("new app.UsersService(");
            int controller = wiring.indexOf("new app.UsersController(");
            assertTrue(repository >= 0 && repository < service && service < controller, wiring);
        }

        @Test
        void writesRoutesToMetadata() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"path\":\"/users/{id}\""), metadata);
            assertTrue(metadata.contains("\"status\":201"), metadata);
            assertTrue(metadata.contains("app.ApiKeyGuard"), metadata);
        }

        @Test
        void writesServicesAndEnumsToMetadata() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"app.UsersService\":[{\"name\":\"promote\",\"params\":[{\"name\":\"id\","
                + "\"type\":\"java.lang.String\"},{\"name\":\"role\",\"type\":\"app.Role\"}],\"returns\":\"app.User\"}]"), metadata);
            assertTrue(metadata.contains("\"app.UsersRepository\":[]"), metadata);
            assertTrue(metadata.contains("\"enums\": {\"app.Role\":[\"MEMBER\",\"OWNER\"]}"), metadata);
            assertTrue(metadata.contains("\"unions\": {\"app.Invite\":[\"app.Invite.Sent\",\"app.Invite.Waitlisted\"]}"), metadata);
            assertTrue(metadata.contains("\"app.Invite.Waitlisted\":[{\"name\":\"position\",\"type\":\"int\""), metadata);
            assertTrue(!metadata.contains("\"app.UsersController\":["), "controllers aren't services: " + metadata);
        }

        @Test
        void hasNoWarnings() {
            assertTrue(compilation.warnings().isEmpty(), compilation.warnings().toString());
        }
    }

    // ------------------------------------------------------------------ generated names

    /** The valid app above lives in package {@code app}, the same name as the wiring's MarlinApp local. */
    @Test
    void providerNamedLikeAGeneratedLocal() {
        Compilation compilation = compile(
            "AppModule", "@Module(controllers = Api.class, providers = Result.class) public final class AppModule {}",
            "Result", "public class Result { public Result() {} }",
            "Api", """
                @dev.blackmarlin.annotations.Public
                @Controller("/api")
                public class Api {
                    public Api(Result result) {}
                    @Get public String hi() { return "hi"; }
                }
                """);
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("app.AppModule_Wiring").contains("var resultProvider = c.provide(app.Result.class, () -> new app.Result())"));
    }

    @Test
    void packagesNamedLikeGeneratedLocals() {
        Compilation compilation = Compilation.compile(Map.of(
            "ctx.AppModule", """
                package ctx;
                import dev.blackmarlin.annotations.Module;
                @Module(imports = c.DataModule.class, controllers = Api.class)
                public final class AppModule {}
                """,
            "ctx.Api", """
                package ctx;
                import dev.blackmarlin.annotations.Controller;
                import dev.blackmarlin.annotations.Get;
                import dev.blackmarlin.annotations.Param;
                @dev.blackmarlin.annotations.Public
                @Controller("/api")
                public class Api {
                    public Api(c.Store store) {}
                    @Get("/{id}") public ctx.Item one(@Param String id) { return new ctx.Item(id); }
                }
                """,
            "ctx.Item", "package ctx; public record Item(String id) {}",
            "c.DataModule", """
                package c;
                import dev.blackmarlin.annotations.Module;
                @Module(providers = Store.class, exports = Store.class)
                public final class DataModule {}
                """,
            "c.Store", "package c; public class Store { public Store() {} }"));
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("ctx.AppModule_Wiring");
        assertTrue(wiring.contains("public void wire(Container container, MarlinApp app)"), wiring);
        assertTrue(wiring.contains("context -> {"), wiring);
    }

    // ------------------------------------------------------------------ client fingerprint

    private static String fingerprint(String controllers, String ordersPath) {
        Compilation compilation = Compilation.compile(Map.of(
            "app.AppModule", "package app; @dev.blackmarlin.annotations.Module(controllers = {" + controllers + "}) public final class AppModule {}",
            "app.Orders", """
                package app;
                @dev.blackmarlin.annotations.Public
                @dev.blackmarlin.annotations.Controller("%s")
                public class Orders { @dev.blackmarlin.annotations.Get public String list() { return ""; } }
                """.formatted(ordersPath),
            "app.Users", """
                package app;
                @dev.blackmarlin.annotations.Public
                @dev.blackmarlin.annotations.Controller("/users")
                public class Users { @dev.blackmarlin.annotations.Get public String list() { return ""; } }
                """));
        compilation.assertSucceeded();
        Matcher m = Pattern.compile("\"fingerprint\": \"([0-9a-f]{16})\"").matcher(compilation.resource("META-INF/marlin/marlin-metadata.json"));
        assertTrue(m.find(), "no fingerprint");
        return m.group(1);
    }

    @Test
    void theClientFingerprintFollowsTheRoutesNotTheirOrder() {
        String first = fingerprint("Orders.class, Users.class", "/orders");
        assertEquals(first, fingerprint("Users.class, Orders.class", "/orders"));
        assertNotEquals(first, fingerprint("Orders.class, Users.class", "/purchases"));
    }

    // ------------------------------------------------------------------ modules

    @Test
    void moduleOnAnInterface() {
        compile("AppModule", "@Module public interface AppModule {}")
            .assertError("@Module goes on a class", "Move it to a final class");
    }

    @Test
    void nestedModule() {
        compile("Outer", """
            public final class Outer {
                @Module public static final class Inner {}
            }
            """).assertError("must be top-level classes", "Move Inner into its own file");
    }

    @Test
    void importThatIsNotAModule() {
        compile(
            "AppModule", "@Module(imports = Helper.class) public final class AppModule {}",
            "Helper", "public class Helper {}")
            .assertError("Helper is listed in imports but isn't a @Module", "Annotate it with @Module");
    }

    @Test
    void controllerWithoutAnnotation() {
        compile(
            "AppModule", "@Module(controllers = Plain.class) public final class AppModule {}",
            "Plain", "public class Plain { public Plain() {} }")
            .assertError("Plain is listed in controllers but has no @Controller", "Add @Controller");
    }

    @Test
    void controllerNotListedInAnyModuleWarns() {
        Compilation compilation = compile(
            "AppModule", "@Module public final class AppModule {}",
            "Orphan", """
                @dev.blackmarlin.annotations.Public
                @Controller("/orphan")
                public class Orphan {
                    public Orphan() {}
                    @Get public String hi() { return "hi"; }
                }
                """);
        compilation.assertSucceeded();
        compilation.assertWarning("Orphan is a @Controller but no @Module lists it");
        assertTrue(compilation.warningLine("Orphan is a @Controller") > 0, "the warning points at the class");
    }

    // ------------------------------------------------------------------ providers and the graph

    @Test
    void missingProvider() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(Repository repository) {} }",
            "Repository", "public class Repository { public Repository() {} }")
            .assertError("Service needs Repository", "Add Repository to providers, or import a module that exports it");
    }

    @Test
    void theAppsMetricsAndConfigNeedNoProvider() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(dev.blackmarlin.core.metrics.Metrics metrics,"
                + " dev.blackmarlin.core.config.Config config) {} }")
            .assertSucceeded();
    }

    @Test
    void dependencyThatIsNotExported() {
        compile(
            "AppModule", "@Module(imports = DataModule.class, providers = Service.class) public final class AppModule {}",
            "DataModule", "@Module(providers = Repository.class) public final class DataModule {}",
            "Service", "public class Service { public Service(Repository repository) {} }",
            "Repository", "public class Repository { public Repository() {} }")
            .assertError("Service needs Repository", "DataModule provides Repository but keeps it private: add Repository to"
                + " DataModule's exports.");
    }

    @Test
    void aDependencyAnotherModuleExportsNamesThatModule() {
        compile(
            "AppModule", "@Module(imports = {OrdersModule.class, DataModule.class}) public final class AppModule {}",
            "OrdersModule", "@Module(providers = Service.class) public final class OrdersModule {}",
            "DataModule", "@Module(providers = Repository.class, exports = Repository.class) public final class DataModule {}",
            "Service", "public class Service { public Service(Repository repository) {} }",
            "Repository", "public class Repository { public Repository() {} }")
            .assertError("Service needs Repository, but OrdersModule doesn't provide it",
                "Import DataModule, which exports it, into OrdersModule.");
    }

    @Test
    void aDependencyNoModuleExportsAsksForAProvider() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(Repository repository) {} }",
            "Repository", "public class Repository { public Repository() {} }")
            .assertError("Service needs Repository", "Add Repository to providers, or import a module that exports it.");
    }

    @Test
    void aProviderFromAnEarlierBuildIsReportedOnTheModule() {
        // As in an incremental build: Service didn't change, so javac reads its class file, which has no lines.
        Compilation earlier = compile(
            "Service", "public class Service { public Service(Repository repository) {} }",
            "Repository", "public class Repository { public Repository() {} }");
        Compilation compilation = Compilation.compileAgainst(earlier, app(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}"));
        compilation.assertError("Service needs Repository, but AppModule doesn't provide it");
        assertTrue(compilation.errorLine("Service needs Repository") > 0, "the error points at AppModule");
    }

    @Test
    void exportThatIsNotProvided() {
        compile(
            "AppModule", "@Module(exports = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service() {} }")
            .assertError("AppModule exports Service, but neither provides it", "Add Service to providers");
    }

    @Test
    void providedTwice() {
        compile(
            "AppModule", """
                @Module(providers = Service.class)
                public final class AppModule {
                    @Provides static Service service() { return new Service(); }
                }
                """,
            "Service", "public class Service { public Service() {} }")
            .assertError("Service is provided twice in AppModule", "Keep one");
    }

    @Test
    void abstractProvider() {
        compile(
            "AppModule", "@Module(providers = Store.class) public final class AppModule {}",
            "Store", "public interface Store {}")
            .assertError("Store in providers is an interface or abstract class", "Provide it with a @Provides method");
    }

    @Test
    void severalPublicConstructors() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", """
                public class Service {
                    public Service() {}
                    public Service(String name) {}
                }
                """)
            .assertError("Service has 2 public constructors", "Keep exactly one");
    }

    @Test
    void serviceMethodsThatThrowCheckedExceptionsSaySoInTheMetadata() {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = Files.class) public final class AppModule {}",
            "Files", """
                public class Files {
                    public Files() {}
                    public String read() throws java.io.IOException { return ""; }
                    public void check() throws IllegalStateException {}
                    public Object around() throws Exception { return null; }
                }
                """);
        compilation.assertSucceeded();
        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("{\"name\":\"read\",\"params\":[],\"returns\":\"java.lang.String\",\"throws\":true}"), metadata);
        assertTrue(metadata.contains("{\"name\":\"check\",\"params\":[],\"returns\":\"void\"}"), metadata);
        assertTrue(metadata.contains("{\"name\":\"around\",\"params\":[],\"returns\":\"java.lang.Object\",\"throws\":true}"), metadata);
    }

    @Test
    void aControllersAccessMistakeIsReportedOnceNotPerRoute() {
        Compilation compilation = compile(
            "AppModule", "@Module(controllers = Orders.class) public final class AppModule {}",
            "Orders", """
                @dev.blackmarlin.annotations.Roles({})
                @Controller("/orders")
                public class Orders {
                    @Get public String list() { return ""; }
                    @Get("/{id}") public String one(@Param String id) { return id; }
                    @dev.blackmarlin.annotations.Delete("/{id}") public void remove(@Param String id) {}
                }
                """);
        compilation.assertError("@Roles({}) on Orders names nothing");
        assertEquals(1, compilation.errors().size(), "Errors: " + compilation.errors());
    }

    @Test
    void aProviderWithSeveralConstructorsIsReportedOnce() {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = {Service.class, Client.class}, exports = Service.class) public final class AppModule {}",
            "Service", """
                public class Service {
                    public Service() {}
                    public Service(String name) {}
                }
                """,
            "Client", "public class Client { public Client(Service service) {} }");
        compilation.assertError("Service has 2 public constructors");
        assertEquals(1, compilation.errors().size(), "Errors: " + compilation.errors());
    }

    @Test
    void instanceProvidesMethod() {
        compile(
            "AppModule", """
                @Module
                public final class AppModule {
                    @Provides Service service() { return new Service(); }
                }
                """,
            "Service", "public class Service {}")
            .assertError("@Provides method service must be static", "Add the static modifier");
    }

    @Test
    void providesMethodReturningAPrimitive() {
        compile("AppModule", """
            @Module
            public final class AppModule {
                @Provides static int port() { return 8080; }
            }
            """).assertError("@Provides method port must return a class or interface type", "Wrap the value");
    }

    @Test
    void injectingAPrimitive() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(int port) {} }")
            .assertError("Can't inject int port", "inject a provider type instead");
    }

    @Test
    void injectingAGenericType() {
        compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(List<String> names) {} }")
            .assertError("Can't inject the generic type java.util.List<java.lang.String>", "Wrap it in a provider class");
    }

    @Test
    void dependencyCycle() {
        compile(
            "AppModule", "@Module(providers = {A.class, B.class}) public final class AppModule {}",
            "A", "public class A { public A(B b) {} }",
            "B", "public class B { public B(A a) {} }")
            .assertError("Dependency cycle: A -> B -> A", "moving shared logic into a third provider");
    }

    @Test
    void twoProvidersOfAnInterfaceAreAmbiguous() {
        var build = compile(
            "AppModule", "@Module(providers = {Greeter.class, WarmTone.class, PlainTone.class}) public final class AppModule {}",
            "Tone", "public interface Tone {}",
            "WarmTone", "public class WarmTone implements Tone { public WarmTone() {} }",
            "PlainTone", "public class PlainTone implements Tone { public PlainTone() {} }",
            "Greeter", "public class Greeter { public Greeter(Tone tone) {} }");
        build.assertError("Greeter needs Tone, and WarmTone and PlainTone are all Tone", "Inject the one you want by its class");
        // Tone is provided twice, not missing: one error, not a second that says to add it.
        assertEquals(List.of(), build.errors().stream().filter(e -> e.contains("doesn't provide it")).toList());
    }

    @Test
    void moduleImportCycle() {
        compile(
            "AppModule", "@Module(imports = {AModule.class, BModule.class}) public final class AppModule {}",
            "AModule", "@Module(imports = BModule.class, providers = A.class, exports = A.class) public final class AModule {}",
            "BModule", "@Module(imports = CModule.class, providers = B.class, exports = B.class) public final class BModule {}",
            "CModule", "@Module(imports = AModule.class) public final class CModule {}",
            "A", "public class A { public A() {} }",
            "B", "public class B { public B(A a) {} }")
            .assertError("Module import cycle: AModule -> BModule -> CModule -> AModule", "into a module both import");
    }

    @Test
    void aModuleImportedTwiceIsNoCycle() {
        compile(
            "AppModule", "@Module(imports = {AModule.class, BModule.class}) public final class AppModule {}",
            "AModule", "@Module(imports = SharedModule.class) public final class AModule {}",
            "BModule", "@Module(imports = SharedModule.class) public final class BModule {}",
            "SharedModule", "@Module(providers = S.class, exports = S.class) public final class SharedModule {}",
            "S", "public class S { public S() {} }")
            .assertSucceeded();
    }

    // ------------------------------------------------------------------ routes

    private static Compilation controller(String body, String... extra) {
        String[] sources = new String[4 + extra.length];
        sources[0] = "AppModule";
        sources[1] = "@Module(controllers = Api.class) public final class AppModule {}";
        sources[2] = "Api";
        sources[3] = "@dev.blackmarlin.annotations.Public @Controller(\"/api\")\npublic class Api {\n    public Api() {}\n" + body + "\n}";
        System.arraycopy(extra, 0, sources, 4, extra.length);
        return compile(sources);
    }

    @Test
    void twoHttpMethodsOnOneRoute() {
        controller("@Get @Post public String both() { return \"\"; }")
            .assertError("both has more than one HTTP method annotation", "Keep one");
    }

    @Test
    void privateRouteMethod() {
        controller("@Get String hidden() { return \"\"; }")
            .assertError("Route method hidden must be public and not static", "Make it a public instance method");
    }

    @Test
    void staticRouteMethod() {
        controller("@Get public static String shared() { return \"\"; }")
            .assertError("Route method shared must be public and not static");
    }

    @Test
    void paramThatIsNotInThePath() {
        controller("@Get(\"/{id}\") public String one(@Param(\"userId\") String userId) { return userId; }")
            .assertError("@Param(\"userId\") doesn't match the path /api/{id}", "Path parameters: [id]", "Rename");
    }

    @Test
    void paramNameDefaultsToTheParameterName() {
        Compilation compilation = controller("@Get(\"/{id}\") public String one(@Param String id) { return id; }");
        compilation.assertSucceeded();
    }

    @Test
    void unannotatedRouteParameter() {
        controller("@Get public String list(String filter) { return filter; }")
            .assertError("Parameter filter of list needs @Param, @Query, @Header, @Body or @Form");
    }

    // ------------------------------------------------------------------ guards

    @Test
    void guardThatDoesNotImplementGuard() {
        compile(
            "AppModule", "@Module(controllers = Api.class, providers = NotAGuard.class) public final class AppModule {}",
            "NotAGuard", "public class NotAGuard { public NotAGuard() {} }",
            "Api", """
                @dev.blackmarlin.annotations.Public
                @Controller("/api")
                @UseGuards(NotAGuard.class)
                public class Api {
                    public Api() {}
                    @Get public String hi() { return "hi"; }
                }
                """)
            .assertError("NotAGuard is used in @UseGuards but doesn't implement Guard", "implements Guard");
    }

    @Test
    void guardThatIsNotProvided() {
        controller(
            "@Get @UseGuards(Gate.class) public String hi() { return \"hi\"; }",
            "Gate", "public class Gate implements Guard { public Gate() {} public boolean canActivate(Context c) { return true; } }")
            .assertError("Guard Gate isn't available in AppModule", "Add it to providers");
    }

    // ------------------------------------------------------------------ failures stop generation

    @Test
    void writesNoWiringForABrokenModule() {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = Service.class) public final class AppModule {}",
            "Service", "public class Service { public Service(Missing missing) {} }",
            "Missing", "public class Missing {}");
        assertFalse(compilation.succeeded());
        assertFalse(compilation.hasClass("app.AppModule_Wiring"));
    }

    @Test
    void aRouteReturningADownloadStreamsItInsteadOfWritingJson() {
        Compilation compilation = compile(
            "AppModule", "@Module(controllers = Files.class) public final class AppModule {}",
            "Files", """
                @dev.blackmarlin.annotations.Public
                @Controller("/files")
                public class Files {
                    public Files() {}
                    @Get("/{name}") public dev.blackmarlin.core.http.Download file(@Param String name) {
                        return dev.blackmarlin.core.http.Download.bytes(new byte[0], "text/plain");
                    }
                }
                """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("app.AppModule_Wiring");
        assertTrue(wiring.contains(".download(result);"), wiring);
        assertFalse(wiring.contains(".json(result)"), wiring);
    }

    @Test
    void aRouteReturningAViewRendersItInsteadOfWritingJson() {
        Compilation compilation = compile(
            "AppModule", "@Module(controllers = Pages.class) public final class AppModule {}",
            "Pages", """
                @dev.blackmarlin.annotations.Public
                @Controller("/pages")
                public class Pages {
                    public Pages() {}
                    @Get("/{name}") @dev.blackmarlin.annotations.Status(202) public dev.blackmarlin.core.http.View page(@Param String name) {
                        return dev.blackmarlin.core.http.View.of("pages/show").with("name", name);
                    }
                }
                """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("app.AppModule_Wiring");
        assertTrue(wiring.contains(".status(202).render(result);"), wiring);
        assertFalse(wiring.contains(".json(result)"), wiring);
    }
}
