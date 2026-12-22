package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** gRPC services (ADR 0037): the wiring, the metadata, and the mistakes the build catches. */
class GrpcServicesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.grpc.*;
        import dev.blackmarlin.core.access.*;
        """;

    /** What protoc's grpc-java plugin generates, cut down to what the processor reads. */
    private static final String GREETER_GRPC = """
        public final class GreeterGrpc {
            public static final String SERVICE_NAME = "shop.Greeter";

            public static io.grpc.ServiceDescriptor getServiceDescriptor() { return null; }

            @io.grpc.stub.annotations.RpcMethod(fullMethodName = SERVICE_NAME + "/SayHello", requestType = Hello.class,
                responseType = Reply.class, methodType = io.grpc.MethodDescriptor.MethodType.UNARY)
            public static io.grpc.MethodDescriptor<Hello, Reply> getSayHelloMethod() { return null; }

            @io.grpc.stub.annotations.RpcMethod(fullMethodName = SERVICE_NAME + "/ListGreetings", requestType = Hello.class,
                responseType = Reply.class, methodType = io.grpc.MethodDescriptor.MethodType.SERVER_STREAMING)
            public static io.grpc.MethodDescriptor<Hello, Reply> getListGreetingsMethod() { return null; }

            @io.grpc.stub.annotations.RpcMethod(fullMethodName = SERVICE_NAME + "/Record", requestType = Hello.class,
                responseType = Reply.class, methodType = io.grpc.MethodDescriptor.MethodType.CLIENT_STREAMING)
            public static io.grpc.MethodDescriptor<Hello, Reply> getRecordMethod() { return null; }

            public static final class GreeterBlockingStub {
            }

            public static GreeterBlockingStub newBlockingStub(io.grpc.Channel channel) { return new GreeterBlockingStub(); }
        }
        """;

    private static final String SAY_HELLO = "public Reply sayHello(Hello request) { return new Reply(request.name()); }";
    private static final String LIST = "public void listGreetings(Hello request, Replies<Reply> replies) {}";
    private static final String RECORD = "public Reply record(Requests<Hello> requests) { return new Reply(\"\"); }";

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Hello", IMPORTS + "public record Hello(String name) {}");
        sources.put("shop.Reply", IMPORTS + "public record Reply(String message) {}");
        sources.put("shop.GreeterGrpc", IMPORTS + GREETER_GRPC);
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Greeter service with {@code annotations} and {@code body}, listed in a module. */
    private static Compilation greeter(String annotations, String body) {
        return compile("Greeter", annotations + "\n@GrpcService(GreeterGrpc.class)\npublic class Greeter {\n" + body + "\n}",
            "AppModule", "@Module(controllers = Greeter.class)\npublic final class AppModule {}");
    }

    private static Compilation greeter(String body) {
        return greeter("@Public", body);
    }

    @Test
    void aServiceIsRegisteredWithEachRpcAndItsAccess() {
        Compilation c = greeter("@Public", """
            @Roles("ADMIN") public Reply sayHello(Hello request, GrpcContext grpc) { return new Reply(request.name()); }
            """ + LIST + "\n" + RECORD);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("dev.blackmarlin.grpc.GrpcServices.of("), wiring);
        assertTrue(wiring.contains("GrpcCalls.unary(shop.GreeterGrpc.getSayHelloMethod()"), wiring);
        assertTrue(wiring.contains("GrpcCalls.serverStreaming(shop.GreeterGrpc.getListGreetingsMethod(), null"), wiring);
        assertTrue(wiring.contains("GrpcCalls.clientStreaming(shop.GreeterGrpc.getRecordMethod(), null"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"service\":\"shop.Greeter\""), metadata);
        assertTrue(metadata.contains("\"method\":\"shop.Greeter/SayHello\""), metadata);
        assertTrue(metadata.contains("\"kind\":\"CLIENT_STREAMING\""), metadata);
    }

    @Test
    void anRpcWithoutAMethodFailsTheBuild() {
        greeter(SAY_HELLO + "\n" + LIST).assertError("Greeter doesn't serve rpc Record of shop.Greeter."
            + " Add `public Reply record(Requests<Hello> requests)`.");
    }

    @Test
    void aMethodOfTheWrongShapeFailsTheBuild() {
        greeter("public void sayHello(Hello request, Replies<Reply> replies) {}\n" + LIST + "\n" + RECORD)
            .assertError("Greeter.sayHello doesn't fit rpc SayHello, which is unary (one request, one reply)."
                + " Write it as `public Reply sayHello(Hello request)`");
        greeter(SAY_HELLO + "\n" + LIST + "\npublic Reply record(Hello request) { return null; }")
            .assertError("Greeter.record doesn't fit rpc Record, which is client streaming");
    }

    @Test
    void aPublicMethodThatIsNoRpcFailsTheBuild() {
        greeter(SAY_HELLO + "\n" + LIST + "\n" + RECORD + "\npublic void helper() {}")
            .assertError("Greeter.helper is public but isn't an rpc of shop.Greeter (its rpcs: SayHello, ListGreetings, Record)."
                + " Make it private");
    }

    @Test
    void twoPublicMethodsWithOneNameFailTheBuild() {
        greeter(SAY_HELLO + "\npublic Reply sayHello(Hello request, GrpcContext grpc) { return null; }\n" + LIST + "\n" + RECORD)
            .assertError("Greeter has two public methods named sayHello");
    }

    @Test
    void aClassThatProtocDidNotGenerateFailsTheBuild() {
        compile("Greeter", "@Public @GrpcService(Hello.class)\npublic class Greeter {}",
            "AppModule", "@Module(controllers = Greeter.class)\npublic final class AppModule {}")
            .assertError("Hello in @GrpcService on Greeter isn't a class protoc's grpc-java plugin generated");
    }

    @Test
    void anAbstractServiceFailsTheBuild() {
        compile("Greeter", "@Public @GrpcService(GreeterGrpc.class)\npublic abstract class Greeter {}",
            "AppModule", "@Module(controllers = Greeter.class)\npublic final class AppModule {}")
            .assertError("Make Greeter a concrete class.");
    }

    @Test
    void aClassCannotBeBothAControllerAndAGrpcService() {
        greeter("@Public @Controller(\"/greet\")", SAY_HELLO + "\n" + LIST + "\n" + RECORD)
            .assertError("Greeter is both a @Controller and a @GrpcService");
    }

    @Test
    void anRpcWithoutAnAccessRuleFailsTheBuild() {
        greeter("", SAY_HELLO + "\n" + LIST + "\n" + RECORD).assertError("rpc shop.Greeter/SayHello");
    }

    @Test
    void aRuleOnAStreamOfRequestsFailsTheBuild() {
        compile("Mine", "public class Mine implements Rule<Hello> { public boolean allows(Principal p, Hello h) { return true; } }",
            "Greeter", """
                @Authenticated
                @GrpcService(GreeterGrpc.class)
                public class Greeter {
                """ + SAY_HELLO + "\n" + LIST + "\n@Permission(rule = Mine.class) " + RECORD + "\n}",
            "AppModule", "@Module(providers = Mine.class, controllers = Greeter.class)\npublic final class AppModule {}")
            .assertError("Greeter.record needs a request to read, but rpc Record streams its requests");
    }

    @Test
    void idempotentFailsTheBuild() {
        greeter("@Public", "@Idempotent " + SAY_HELLO + "\n" + LIST + "\n" + RECORD)
            .assertError("@Idempotent on Greeter.sayHello is for HTTP routes; gRPC services don't run it. Remove it, and take"
                + " an idempotency key in the request message instead.");
    }

    private static final String GUARD = "public class OpenHours implements dev.blackmarlin.core.http.Guard {"
        + " public boolean canActivate(dev.blackmarlin.core.http.Context ctx) { return true; } }";
    private static final String TIMING = "public class Timing implements dev.blackmarlin.core.http.Interceptor {"
        + " public Object intercept(dev.blackmarlin.core.http.Invocation i) throws Exception { return i.proceed(); } }";

    @Test
    void guardsAndInterceptorsAreWiredAsForRoutes() {
        Compilation c = compile("OpenHours", GUARD, "Timing", TIMING,
            "Greeter", "@Public @UseInterceptors(Timing.class) @GrpcService(GreeterGrpc.class)\npublic class Greeter {\n"
                + "@UseGuards(OpenHours.class) @RateLimit(requests = 5, per = \"PT1M\") @QueryBudget(3) " + SAY_HELLO + "\n"
                + LIST + "\n" + RECORD + "\n}",
            "AppModule", "@Module(providers = {OpenHours.class, Timing.class}, controllers = Greeter.class)\n"
                + "public final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(".withGuards(List.of(openHours))"), wiring);
        // The rate limit outermost, then the budget, then the class's interceptors.
        assertTrue(wiring.contains(".withInterceptors(List.of(new dev.blackmarlin.core.http.RateLimitInterceptor("), wiring);
        assertTrue(wiring.contains("new dev.blackmarlin.core.http.QueryBudgetInterceptor(3, \"shop.Greeter/SayHello\"), timing))"),
            wiring);
        // The class's interceptor applies to every rpc; the guard only to the method it's on.
        assertTrue(wiring.contains("getListGreetingsMethod(), null,"), wiring);
        assertTrue(wiring.split("withGuards").length == 2, wiring);
        assertTrue(wiring.split("withInterceptors").length == 4, wiring);
    }

    @Test
    void aGuardThatIsNoGuardFailsTheBuild() {
        compile("OpenHours", "public class OpenHours {}",
            "Greeter", "@Public @GrpcService(GreeterGrpc.class)\npublic class Greeter {\n@UseGuards(OpenHours.class) "
                + SAY_HELLO + "\n" + LIST + "\n" + RECORD + "\n}",
            "AppModule", "@Module(providers = OpenHours.class, controllers = Greeter.class)\npublic final class AppModule {}")
            .assertError("OpenHours is used in @UseGuards but doesn't implement Guard. Add `implements Guard` to it.");
    }

    @Test
    void anInterceptorThatIsNoProviderFailsTheBuild() {
        compile("Timing", TIMING,
            "Greeter", "@Public @UseInterceptors(Timing.class) @GrpcService(GreeterGrpc.class)\npublic class Greeter {\n"
                + SAY_HELLO + "\n" + LIST + "\n" + RECORD + "\n}",
            "AppModule", "@Module(controllers = Greeter.class)\npublic final class AppModule {}")
            .assertError("Interceptor Timing isn't available in AppModule. Add it to providers");
    }

    @Test
    void aRateLimitThatAllowsNothingFailsTheBuild() {
        greeter("@Public", "@RateLimit(requests = 0, per = \"PT1M\") " + SAY_HELLO + "\n" + LIST + "\n" + RECORD)
            .assertError("@RateLimit(requests = 0) allows nothing.");
    }

    @Test
    void aRateLimitOnAMethodThatIsNoRpcFailsTheBuild() {
        greeter("@Public", SAY_HELLO + "\n" + LIST + "\n" + RECORD + "\n@RateLimit(requests = 1, per = \"PT1M\") private void helper() {}")
            .assertError("@RateLimit goes on a route method, an rpc method or a @Controller.");
    }

    /** An AppModule whose body is {@code body}, such as @Provides methods. */
    private static Compilation clients(String body) {
        return compile("AppModule", "@Module\npublic final class AppModule {\n" + body + "\n}");
    }

    private static final String CLIENT = """
        @Provides
        @GrpcClient("greeter")
        static GreeterGrpc.GreeterBlockingStub greeter(GrpcChannel channel) {
            return GreeterGrpc.newBlockingStub(channel);
        }
        """;

    @Test
    void aClientGetsItsChannelAndIsRecorded() {
        Compilation c = clients(CLIENT);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("shop.AppModule.greeter(dev.blackmarlin.grpc.GrpcChannel.fromConfig(app, \"greeter\"))"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"clients\": [{\"name\":\"greeter\",\"service\":\"shop.Greeter\","
            + "\"stub\":\"shop.GreeterGrpc.GreeterBlockingStub\",\"provider\":\"shop.AppModule#greeter\""), metadata);
    }

    @Test
    void aClientWithoutAChannelFailsTheBuild() {
        clients("@Provides @GrpcClient(\"greeter\") static GreeterGrpc.GreeterBlockingStub greeter() { return null; }")
            .assertError("@GrpcClient method greeter doesn't take a GrpcChannel");
    }

    @Test
    void aChannelWithoutGrpcClientFailsTheBuild() {
        clients("@Provides static GreeterGrpc.GreeterBlockingStub greeter(GrpcChannel channel) { return null; }")
            .assertError("@Provides method greeter takes a GrpcChannel, but nothing says which service it calls."
                + " Add @GrpcClient(\"billing\")");
    }

    @Test
    void twoChannelsFailTheBuild() {
        clients("@Provides @GrpcClient(\"greeter\") static GreeterGrpc.GreeterBlockingStub greeter(GrpcChannel a, GrpcChannel b)"
            + " { return null; }").assertError("@GrpcClient method greeter takes two GrpcChannels");
    }

    @Test
    void aClientNameThatIsNoSettingFailsTheBuild() {
        clients(CLIENT.replace("\"greeter\"", "\"the greeter\"")).assertError("@GrpcClient(\"the greeter\") on greeter isn't a client name");
    }

    @Test
    void grpcClientOutsideProvidesFailsTheBuild() {
        compile("Callers", "public class Callers {\n@GrpcClient(\"greeter\") public GreeterGrpc.GreeterBlockingStub greeter("
            + "GrpcChannel channel) { return null; }\n}", "AppModule", "@Module(providers = Callers.class)\npublic final class AppModule {}")
            .assertError("@GrpcClient goes on a @Provides method in a module");
    }

    @Test
    void anUnlistedServiceGetsAWarning() {
        compile("Greeter", "@Public @GrpcService(GreeterGrpc.class)\npublic class Greeter {\n" + SAY_HELLO + "\n" + LIST + "\n"
            + RECORD + "\n}", "AppModule", "@Module\npublic final class AppModule {}")
            .assertWarning("Greeter is a @GrpcService but no @Module lists it in controllers");
    }
}
