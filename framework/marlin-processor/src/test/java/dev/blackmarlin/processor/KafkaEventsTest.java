package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.kafka.EventType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Kafka events (ADR 0036): the generated _Event classes, consumer wiring, and the mistakes the build catches. */
class KafkaEventsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.kafka.*;
        import dev.blackmarlin.validation.*;
        import java.util.List;
        import java.util.UUID;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static final String PLACED = "@Event(\"orders.placed\")\npublic record OrderPlaced(@Key UUID orderId, @NotBlank String customer, long cents) {}";

    /** OrderPlaced, plus a Billing service with {@code body}, listed in a module. */
    private static Compilation billing(String body) {
        return compile("OrderPlaced", PLACED,
            "Billing", "public class Billing {\n" + body + "\n}",
            "AppModule", "@Module(providers = Billing.class)\npublic final class AppModule {}");
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEventGetsATypeThatSendsAndReadsIt() throws Exception {
        Compilation c = billing("@Consumer public void on(OrderPlaced event) {}");
        c.assertSucceeded();
        assertTrue(c.resource("META-INF/services/dev.blackmarlin.kafka.EventType").contains("shop.OrderPlaced_Event"));

        EventType<Object> type = (EventType<Object>) c.load("shop.OrderPlaced_Event").getField("TYPE").get(null);
        assertEquals("orders.placed", type.topic());
        Class<?> record = c.load("shop.OrderPlaced");
        UUID id = UUID.randomUUID();
        Object event = record.getConstructors()[0].newInstance(id, "ada", 1250L);
        assertEquals(id.toString(), type.key(event));
        assertNull(type.name(event));
        Object back = type.read(dev.blackmarlin.core.json.Json.writeBytes(event), null);
        assertEquals(event, back);
        Object blank = record.getConstructors()[0].newInstance(id, " ", 1L);
        try {
            type.validate(blank);
            throw new AssertionError("a blank customer passed validation");
        } catch (dev.blackmarlin.core.validation.ValidationException expected) {
            assertTrue(expected.getMessage().contains("customer") || !expected.violations().isEmpty());
        }
    }

    @Test
    void theWiringRegistersEachConsumer() {
        Compilation c = billing("""
            @Consumer public void on(OrderPlaced event) {}
            @Consumer(group = "audit", concurrency = 3, attempts = 5) public void audit(OrderPlaced event, EventContext context) {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(String.join("\n",
            "        dev.blackmarlin.kafka.Consumers.of(c).consumer(shop.OrderPlaced_Event.TYPE, \"\",",
            "            (kafkaEvent, kafkaContext) -> billing.on(kafkaEvent), \"Billing#on\", 1, 3);")), wiring);
        assertTrue(wiring.contains("(kafkaEvent, kafkaContext) -> billing.audit(kafkaEvent, kafkaContext), \"Billing#audit\", 3, 5);"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"events\": [{\"topic\":\"orders.placed\",\"type\":\"shop.OrderPlaced\""), metadata);
        assertTrue(metadata.contains("\"keys\":[\"shop.OrderPlaced.orderId\"]"), metadata);
        assertTrue(metadata.contains("{\"source\":\"shop.Billing#audit\",\"group\":\"audit\",\"concurrency\":3,\"attempts\":5}"), metadata);
        assertTrue(metadata.contains("\"shop.OrderPlaced\":[{\"name\":\"orderId\""), "the event's schema is in the metadata: " + metadata);
    }

    @Test
    void aProviderInTwoModulesIsOneConsumerInTheMetadata() {
        Compilation c = compile("OrderPlaced", PLACED,
            "Billing", "public class Billing {\n@Consumer public void on(OrderPlaced event, EventContext context) {}\n}",
            "AppModule", "@Module(providers = Billing.class)\npublic final class AppModule {}",
            "OtherModule", "@Module(providers = Billing.class)\npublic final class OtherModule {}");
        c.assertSucceeded();
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        String consumer = "{\"source\":\"shop.Billing#on\",\"group\":null,\"concurrency\":1,\"attempts\":3}";
        assertEquals(metadata.indexOf(consumer), metadata.lastIndexOf(consumer), metadata);
        assertTrue(!metadata.contains("\"dev.blackmarlin.kafka.EventContext\":"), "EventContext isn't an API schema: " + metadata);
    }

    @Test
    void aSealedInterfacePutsSeveralRecordsOnOneTopic() {
        Compilation c = compile("OrderEvent", """
            @Event("orders")
            public sealed interface OrderEvent permits OrderEvent.Placed, OrderEvent.Cancelled {
                record Placed(@Key UUID orderId, long cents) implements OrderEvent {}
                record Cancelled(@Key UUID orderId, String reason) implements OrderEvent {}
            }
            """,
            "Billing", "public class Billing {\n@Consumer public void on(OrderEvent event) {}\n}",
            "AppModule", "@Module(providers = Billing.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        String type = c.generatedSource("shop.OrderEvent_Event");
        assertTrue(type.contains("case shop.OrderEvent.Placed e -> \"Placed\";"), type);
        assertTrue(type.contains("case \"Cancelled\" -> dev.blackmarlin.core.json.Json.read(json, shop.OrderEvent.Cancelled.class);"), type);
        assertTrue(type.contains("but OrderEvent events are one of Placed, Cancelled."), type);
    }

    @Test
    void anEventIsARecordOrASealedInterface() {
        compile("OrderPlaced", "@Event(\"orders.placed\")\npublic class OrderPlaced {}")
            .assertError("@Event goes on a record, or on a sealed interface whose records share the topic. Make OrderPlaced a record");
    }

    @Test
    void aSealedEventPermitsOnlyRecords() {
        compile("OrderEvent", """
            @Event("orders")
            public sealed interface OrderEvent permits OrderEvent.Placed {
                final class Placed implements OrderEvent {}
            }
            """).assertError("@Event OrderEvent permits Placed, which isn't a record");
    }

    @Test
    void aTopicNameIsOneKafkaAccepts() {
        compile("OrderPlaced", "@Event(\"orders placed\")\npublic record OrderPlaced(String id) {}")
            .assertError("\"orders placed\" isn't a Kafka topic name");
    }

    @Test
    void anEventHasOneKey() {
        compile("OrderPlaced", "@Event(\"orders.placed\")\npublic record OrderPlaced(@Key UUID orderId, @Key String customer) {}")
            .assertError("OrderPlaced has two @Key components, orderId and customer");
    }

    @Test
    void aKeyIsASimpleValue() {
        compile("OrderPlaced", "@Event(\"orders.placed\")\npublic record OrderPlaced(@Key List<String> lines) {}")
            .assertError("@Key OrderPlaced.lines is a java.util.List<java.lang.String>. Use a String, UUID, number or enum");
    }

    @Test
    void aTopicCarriesOneType() {
        compile("OrderPlaced", PLACED, "OrderPlacedAgain", "@Event(\"orders.placed\")\npublic record OrderPlacedAgain(String id) {}")
            .assertError("Topic orders.placed has two event types");
    }

    private static final String TIMING = "public class Timing implements dev.blackmarlin.core.http.Interceptor {"
        + " public Object intercept(dev.blackmarlin.core.http.Invocation i) throws Exception { return i.proceed(); } }";
    private static final String GUARD = "public class OpenHours implements dev.blackmarlin.core.http.Guard {"
        + " public boolean canActivate(dev.blackmarlin.core.http.Context ctx) { return true; } }";

    @Test
    void interceptorsOnAConsumerAreWired() {
        Compilation c = compile("OrderPlaced", PLACED, "Timing", TIMING, "Audit", TIMING.replace("Timing", "Audit"),
            "Billing", "@UseInterceptors(Timing.class)\npublic class Billing {\n"
                + "@Consumer @UseInterceptors(Audit.class) public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module(providers = {Timing.class, Audit.class, Billing.class})\npublic final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("\"Billing#on\", 1, 3, List.of(timing, audit));"), wiring);
    }

    @Test
    void aGuardOnAConsumerFailsTheBuild() {
        String error = "@UseGuards on Billing.on can't work: an event has no caller to allow or deny, and the publisher was"
            + " checked when it published. Remove it; if the rule is about the event's content, use an interceptor that returns"
            + " without calling proceed() to skip the event.";
        compile("OrderPlaced", PLACED, "OpenHours", GUARD,
            "Billing", "public class Billing {\n@Consumer @UseGuards(OpenHours.class) public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module(providers = {OpenHours.class, Billing.class})\npublic final class AppModule {}")
            .assertError(error);
        compile("OrderPlaced", PLACED, "OpenHours", GUARD,
            "Billing", "@UseGuards(OpenHours.class)\npublic class Billing {\n@Consumer public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module(providers = {OpenHours.class, Billing.class})\npublic final class AppModule {}")
            .assertError("@UseGuards on Billing can't work: an event has no caller to allow or deny");
    }

    @Test
    void anInterceptorOnAConsumerThatIsNoProviderFailsTheBuild() {
        compile("OrderPlaced", PLACED, "Timing", TIMING,
            "Billing", "public class Billing {\n@Consumer @UseInterceptors(Timing.class) public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module(providers = Billing.class)\npublic final class AppModule {}")
            .assertError("Interceptor Timing isn't available in AppModule. Add it to providers");
    }

    @Test
    void aConsumerIsPublic() {
        billing("@Consumer void on(OrderPlaced event) {}").assertError("@Consumer method Billing.on must be public and not static");
    }

    @Test
    void aConsumerTakesTheEvent() {
        billing("@Consumer public void on() {}")
            .assertError("Billing.on is a @Consumer, so it takes the event, and optionally an EventContext");
        billing("@Consumer public void on(OrderPlaced event, String extra) {}")
            .assertError("Billing.on is a @Consumer, so it takes the event, and optionally an EventContext");
    }

    @Test
    void theEventComesFirst() {
        billing("@Consumer public void on(EventContext context) {}").assertError("Billing.on takes the EventContext first");
    }

    @Test
    void aConsumerTakesAnEventType() {
        billing("public record Note(String text) {}\n@Consumer public void on(Note note) {}")
            .assertError("Billing.on takes Note, which has no @Event, so there's no topic to read. Add @Event(\"topic\") to Note.");
    }

    @Test
    void aConsumerOfAJdkTypeIsToldToTakeAnEventRecord() {
        billing("@Consumer public void on(String text) {}")
            .assertError("Billing.on takes String, which has no @Event, so there's no topic to read. A consumer takes a record"
                + " with @Event(\"topic\"): write one with `marlin g event <name>`, and take it instead of String.");
    }

    @Test
    void aConsumerOfOneRecordOfASealedEventTakesTheInterface() {
        compile("OrderEvent", """
            @Event("orders")
            public sealed interface OrderEvent permits OrderEvent.Placed {
                record Placed(UUID orderId) implements OrderEvent {}
            }
            """, "Billing", "public class Billing {\n@Consumer public void on(OrderEvent.Placed event) {}\n}",
            "AppModule", "@Module(providers = Billing.class)\npublic final class AppModule {}")
            .assertError("Billing.on takes Placed, one of the types on OrderEvent's topic. Consume OrderEvent and switch on it");
    }

    @Test
    void consumerSettingsAreChecked() {
        billing("@Consumer(attempts = 0) public void on(OrderPlaced event) {}").assertError("@Consumer on Billing.on: attempts is 0");
        billing("@Consumer(concurrency = -1) public void on(OrderPlaced event) {}").assertError("@Consumer on Billing.on: concurrency is -1");
        billing("@Consumer(group = \"bad group\") public void on(OrderPlaced event) {}")
            .assertError("group \"bad group\" isn't a consumer group name");
    }

    @Test
    void twoConsumersOfOneTopicNeedTheirOwnGroups() {
        billing("@Consumer public void on(OrderPlaced event) {}\n@Consumer public void again(OrderPlaced event) {}")
            .assertError("both consume orders.placed in the app's group", "Give one its own group: @Consumer(group = \"billing\").");
    }

    @Test
    void aConsumerIsNotOnAController() {
        compile("OrderPlaced", PLACED,
            "OrdersController", "@Controller(\"/orders\") @Public\npublic class OrdersController {\n@Consumer public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module(controllers = OrdersController.class)\npublic final class AppModule {}")
            .assertError("@Consumer goes on a provider, not a controller");
    }

    @Test
    void aConsumerNobodyListsIsAWarning() {
        compile("OrderPlaced", PLACED, "Billing", "public class Billing {\n@Consumer public void on(OrderPlaced event) {}\n}",
            "AppModule", "@Module\npublic final class AppModule {}")
            .assertWarning("Billing has @Consumer methods but no @Module lists it in providers");
    }
}
