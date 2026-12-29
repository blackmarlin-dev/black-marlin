package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Socket classes (ADR 0069): the wiring, and every mistake the build catches. */
class SocketsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.sockets.*;
        import dev.blackmarlin.core.access.*;
        import dev.blackmarlin.core.http.*;
        import dev.blackmarlin.validation.*;
        import java.util.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Say", IMPORTS + "public record Say(@NotBlank String text) {}");
        sources.put("shop.Plain", IMPORTS + "public record Plain(String text) {}");
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A ChatSocket with {@code annotations} and {@code body}, listed in a module. */
    private static Compilation chat(String annotations, String body) {
        return compile("ChatSocket", annotations + "\npublic class ChatSocket {\n" + body + "\n}",
            "AppModule", "@Module(controllers = ChatSocket.class)\npublic final class AppModule {}");
    }

    private static Compilation chat(String body) {
        return chat("@Authenticated @Socket(\"/chat\")", body);
    }

    @Test
    void aSocketIsRegisteredWithItsAccessParametersAndMessages() {
        Compilation c = chat("@Authenticated @Socket(\"/chat\")", """
            private final Sockets sockets;
            public ChatSocket(Sockets sockets) { this.sockets = sockets; }
            @OnOpen void joined(SocketSession session, @Query("room") String room, @Header("X-Client") Optional<String> client) {}
            @OnMessage("say") void say(SocketSession session, Say say) {}
            @Roles("ADMIN") @OnMessage("kick") void kick(Plain who, SocketSession session) {}
            @OnMessage("ping") void ping() {}
            @OnClose void left(SocketSession session, CloseReason reason) {}
            @OnBinary void bytes(SocketSession session, byte[] bytes) {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("new shop.ChatSocket(dev.blackmarlin.sockets.Sockets.of(c))"), wiring);
        assertTrue(wiring.contains("// WebSocket /chat -> ChatSocket (signed in)\n"), wiring);
        assertTrue(wiring.contains("SocketEndpoint.at(\"/chat\", \"shop.ChatSocket\")"), wiring);
        assertTrue(wiring.contains(".access(app.access(dev.blackmarlin.core.access.AccessRule.authenticated()))"), wiring);
        assertTrue(wiring.contains(".requireQuery(\"room\")"), wiring);
        assertTrue(wiring.contains("chatSocket.joined(session, session.query(\"room\").orElseThrow(),"
            + " session.header(\"X-Client\"))"), wiring);
        assertTrue(wiring.contains(".onMessage(\"say\", shop.Say.class, null,"), wiring);
        assertTrue(wiring.contains("chatSocket.say(session, shop.Say_Validator.checked(data))"), wiring);
        assertTrue(wiring.contains(".onMessage(\"kick\", shop.Plain.class, app.access(dev.blackmarlin.core.access.AccessRule"
            + ".authenticated().anyRole(\"ADMIN\")),"), wiring);
        assertTrue(wiring.contains("chatSocket.kick(data, session)"), wiring);
        assertTrue(wiring.contains(".onMessage(\"ping\", null, null,"), wiring);
        assertTrue(wiring.contains(".onClose((session, reason) -> chatSocket.left(session, reason))"), wiring);
        assertTrue(wiring.contains(".onBinary((session, bytes) -> chatSocket.bytes(session, bytes))"), wiring);
    }

    @Test
    void aPublicSocketHasNoAccessCheckAndTheAppDefaultApplies() {
        String wiring = chat("@Public @Socket(\"/echo\")", "@OnText void echo(SocketSession s, String text) {}")
            .generatedSource("shop.AppModule_Wiring");
        assertTrue(!wiring.contains(".access("), wiring);
        assertTrue(wiring.contains(".onText((session, text) -> chatSocket.echo(session, text))"), wiring);

        Compilation byDefault = compile("ChatSocket", "@Socket(\"/chat\") public class ChatSocket {}",
            "AppModule", "@Authenticated @Module(controllers = ChatSocket.class) public final class AppModule {}");
        byDefault.assertSucceeded();
        assertTrue(byDefault.generatedSource("shop.AppModule_Wiring").contains("AccessRule.authenticated()"));
    }

    @Test
    void aSocketWithoutAnAccessRuleFailsTheBuild() {
        chat("@Socket(\"/chat\")", "").assertError("ChatSocket doesn't say who may connect, and sockets are denied by default."
            + " Add @Public, @Authenticated, @Roles(...) or @Permission(...) to ChatSocket");
    }

    @Test
    void aPathThatIsNoFixedPathFailsTheBuild() {
        chat("@Public @Socket(\"chat\")", "").assertError("@Socket(\"chat\") on ChatSocket isn't a path. Use one starting with /");
        chat("@Public @Socket(\"/rooms/{id}\")", "").assertError("@Socket(\"/rooms/{id}\") on ChatSocket has a path parameter,"
            + " which sockets don't take. Use a fixed path and a query value instead");
    }

    @Test
    void httpAnnotationsOnASocketFailTheBuild() {
        chat("@Idempotent @OnMessage(\"say\") void say() {}").assertError("@Idempotent on ChatSocket.say doesn't apply to"
            + " socket methods. Remove it, and send an id in the message for the method to check.");
        chat("@Public @UseInterceptors({}) @Socket(\"/chat\")", "").assertError("@UseInterceptors on ChatSocket is for HTTP"
            + " routes; sockets don't run it.");
        chat("@Authenticated @SecondFactor @Socket(\"/chat\")", "").assertError("@SecondFactor on ChatSocket is for HTTP"
            + " routes; sockets don't run it. Remove it, and check the caller's claims in a guard on the class.");
        chat("@UseGuards({}) @OnMessage(\"say\") void say() {}").assertError("@UseGuards on ChatSocket.say doesn't apply to"
            + " socket methods. Guards run when a client connects: put @UseGuards on the class.");
        chat("@RateLimit(requests = 5, per = \"PT1S\") @OnMessage(\"say\") void say() {}").assertError("@RateLimit on"
            + " ChatSocket.say doesn't apply to socket methods. Remove it; marlin.sockets.max-messages-per-second limits each"
            + " connection.");
    }

    @Test
    void aRuleThatNeedsARequestFailsTheBuild() {
        String rule = "public final class Weekdays implements Rule<Context> {"
            + " public boolean allows(Principal p, Context c) { return true; } }";
        compile("Weekdays", rule, "ChatSocket", "@Permission(rule = Weekdays.class) @Socket(\"/chat\") public class ChatSocket {}",
            "AppModule", "@Module(controllers = ChatSocket.class) public final class AppModule {}")
            .assertError("@Permission(rule = ...) on ChatSocket needs a request to read, which a socket doesn't have.");
        compile("Weekdays", rule, "ChatSocket", "@Authenticated @Socket(\"/chat\") public class ChatSocket {"
            + " @Permission(rule = Weekdays.class) @OnMessage(\"say\") void say() {} }",
            "AppModule", "@Module(controllers = ChatSocket.class) public final class AppModule {}")
            .assertError("@Permission(rule = ...) on ChatSocket.say isn't supported on sockets.");
    }

    @Test
    void aHandlerOutsideASocketFailsTheBuild() {
        compile("Chat", "public class Chat { @OnMessage(\"say\") void say() {} }")
            .assertError("@OnMessage on Chat.say only works in a @Socket class. Add @Socket(\"/path\") to Chat, or remove"
                + " @OnMessage.");
    }

    @Test
    void aSocketThatIsAlsoAControllerFailsTheBuild() {
        chat("@Public @Controller(\"/chat\") @Socket(\"/chat\")", "").assertError("ChatSocket is both a @Socket and a"
            + " @Controller. Serve sockets and HTTP routes from separate classes that share a service.");
    }

    @Test
    void aSocketNoModuleListsIsAWarning() {
        compile("ChatSocket", "@Public @Socket(\"/chat\") public class ChatSocket {}")
            .assertWarning("ChatSocket is a @Socket but no @Module lists it in controllers, so clients can't connect to it.");
    }

    @Test
    void handlerMethodsOfTheWrongShapeFailTheBuild() {
        chat("@OnOpen @OnClose void both() {}").assertError("ChatSocket.both has @OnOpen and @OnClose. Keep one per method.");
        chat("@OnOpen private void opened() {}").assertError("ChatSocket.opened is private, but @OnOpen methods are called on"
            + " the socket.");
        chat("@OnOpen static void opened() {}").assertError("ChatSocket.opened is static");
        chat("@OnMessage(\"say\") String say() { return \"\"; }").assertError("ChatSocket.say returns java.lang.String, but"
            + " @OnMessage methods return nothing. Make it void, and answer with session.send(type, data).");
        chat("@OnOpen void a() {}\n@OnOpen void b() {}").assertError("ChatSocket has two @OnOpen methods, a and b. Keep one.");
    }

    @Test
    void aSocketInAnotherPackageThanItsModuleNeedsPublicMethods() {
        String socket = IMPORTS.replace("package shop;", "package shop.chat;")
            + "@Authenticated @Socket(\"/chat\") public class ChatSocket {\n%s\n}";
        String module = IMPORTS + "@Module(controllers = shop.chat.ChatSocket.class) public final class AppModule {}";
        Compilation.compile(Map.of("shop.chat.ChatSocket", socket.formatted("@OnOpen void opened() {}"),
            "shop.AppModule", module)).assertError("ChatSocket.opened isn't public, and AppModule's generated wiring calls"
            + " it from another package (shop). Make it public.");
        Compilation.compile(Map.of("shop.chat.ChatSocket", socket.formatted("@OnOpen public void opened() {}"),
            "shop.AppModule", module)).assertSucceeded();
    }

    @Test
    void messageTypesAreNamedOnceAndNotError() {
        chat("@OnMessage(\"say\") void a() {}\n@OnMessage(\"say\") void b() {}")
            .assertError("ChatSocket takes \"say\" messages in both a and b. Keep one @OnMessage(\"say\").");
        chat("@OnMessage(\"error\") void a() {}").assertError("@OnMessage(\"error\") on ChatSocket.a uses the type Marlin sends"
            + " failures as. Name the message type");
        chat("@OnMessage(\" \") void a() {}").assertError("@OnMessage(\" \") on ChatSocket.a has no type.");
    }

    @Test
    void accessRulesGoOnTheSocketOrAMessage() {
        chat("@Roles(\"ADMIN\") @OnOpen void opened() {}").assertError("ChatSocket.opened has an access rule, but only"
            + " @OnMessage methods take one: @OnOpen runs for every connection. Put the rule on ChatSocket");
        chat("@Public @OnMessage(\"say\") void say() {}").assertError("ChatSocket.say is @Public, but its callers have already"
            + " passed ChatSocket's rule to connect.");
    }

    @Test
    void parametersAHandlerCannotTakeFailTheBuild() {
        chat("@OnOpen void opened(@Query(\"page\") int page) {}").assertError("ChatSocket.opened takes @Query int page, but"
            + " socket values are String (required) or Optional<String>.");
        chat("@OnMessage(\"say\") void say(@Query(\"room\") String room) {}").assertError("ChatSocket.say takes @Query room,"
            + " but only @OnOpen reads the request that opened the connection.");
        chat("@OnMessage(\"say\") void say(List<Plain> lines) {}").assertError("ChatSocket.say takes java.util.List<shop.Plain>"
            + " lines as the message's data, which isn't supported. Use a record");
        chat("@OnMessage(\"say\") void say(int count) {}").assertError("ChatSocket.say takes int count as the message's data");
        chat("@OnMessage(\"say\") void say(Say a, Plain b) {}").assertError("ChatSocket.say can't take Plain b. @OnMessage"
            + " methods take the SocketSession and one parameter for the message's data, such as a record.");
        chat("@OnClose void left(String why) {}").assertError("ChatSocket.left can't take String why. @OnClose methods take the"
            + " SocketSession and the CloseReason.");
    }

    @Test
    void textAndEnvelopesCannotShareASocket() {
        chat("@OnText void text(String text) {}\n@OnMessage(\"say\") void say() {}").assertError("ChatSocket has both @OnText"
            + " and @OnMessage methods, but a text message goes to one of them.");
    }

    @Test
    void presenceAndSendsGoIntoTheWiringAndTheMetadata() {
        Compilation c = chat("@Authenticated @Presence(statuses = {\"online\", \"away\"})"
            + " @Sends(type = \"said\", data = Plain.class) @Sends(type = \"cleared\") @Socket(\"/chat\")", """
            @OnOpen void joined(SocketSession session, @Query("room") String room, @Query("since") Optional<String> since) {}
            @OnMessage("say") void say(SocketSession session, Say say) {}
            @Roles("ADMIN") @OnMessage("clear") void clear() {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(".accessSummary(\"signed in\")"), wiring);
        assertTrue(wiring.contains(".presence(\"online\", \"away\")"), wiring);
        assertTrue(wiring.contains(".sends(\"said\", \"cleared\")"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"sockets\": [{\"path\":\"/chat\",\"class\":\"shop.ChatSocket\",\"module\":\"shop.AppModule\""),
            metadata);
        assertTrue(metadata.contains("\"query\":[{\"name\":\"room\",\"required\":true},{\"name\":\"since\",\"required\":false}]"),
            metadata);
        assertTrue(metadata.contains("{\"type\":\"say\",\"data\":\"shop.Say\",\"access\":null,\"handler\":\"shop.ChatSocket#say\"}"),
            metadata);
        assertTrue(metadata.contains("\"sends\":[{\"type\":\"said\",\"data\":\"shop.Plain\"},{\"type\":\"cleared\",\"data\":null}]"),
            metadata);
        assertTrue(metadata.contains("\"presence\":{\"statuses\":[\"online\",\"away\"]}"), metadata);
        assertTrue(metadata.contains("\"shop.Say\":"), metadata);
        assertTrue(metadata.contains("\"shop.Plain\":"), metadata);
    }

    @Test
    void presenceTypesAreMarlins() {
        chat("@OnMessage(\"presence.joined\") void a() {}").assertError("@OnMessage(\"presence.joined\") on ChatSocket.a uses"
            + " a presence.* type, which Marlin keeps for presence (ADR 0096). Name the message type differently, such as"
            + " @OnMessage(\"joined\").");
        chat("@Authenticated @Sends(type = \"presence.left\") @Socket(\"/chat\")", "").assertError("@Sends(type ="
            + " \"presence.left\") on ChatSocket is a type Marlin sends itself.");
        chat("@Authenticated @Sends(type = \"said\") @Sends(type = \"said\") @Socket(\"/chat\")", "")
            .assertError("@Sends(type = \"said\") on ChatSocket is listed twice.");
        chat("@Authenticated @Sends(type = \"said\", data = List.class) @Socket(\"/chat\")", "")
            .assertError("@Sends(type = \"said\", data = List.class) on ChatSocket names a class that isn't a record.");
    }

    @Test
    void presenceNeedsEnvelopesAndDistinctStatuses() {
        chat("@Authenticated @Presence @Socket(\"/chat\")", "@OnText void text(String text) {}").assertError("ChatSocket"
            + " has @Presence and @OnText, but presence needs JSON envelopes");
        chat("@Authenticated @Presence(statuses = {\"away\", \"away\"}) @Socket(\"/chat\")", "").assertError("@Presence"
            + "(statuses) on ChatSocket has \"away\" twice. Use distinct statuses of 1 to 32 characters");
        compile("Chat", "@Presence public class Chat {}").assertError("@Presence on Chat only works on a @Socket class.");
        compile("Chat", "@Sends(type = \"said\") public class Chat {}").assertError("@Sends on Chat only works on a @Socket"
            + " class.");
    }
}
