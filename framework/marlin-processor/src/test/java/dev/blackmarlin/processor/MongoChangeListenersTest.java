package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MongoChangeListenersTest {
    private static final String IMPORTS = """
        package shop;
        import dev.blackmarlin.mongo.*;
        import dev.blackmarlin.mongo.DocumentChange.Operation;
        import dev.blackmarlin.annotations.Controller;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.annotations.Provides;
        import dev.blackmarlin.core.config.Config;
        import org.bson.types.ObjectId;
        """;

    /** An Order document, a listener class with {@code body}, and a module listing {@code providers}. */
    private static Map<String, String> sources(String listener, String providers) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + """
            @Document("orders")
            public record Order(@Id ObjectId id, String status) {}
            """);
        sources.put("shop.Plain", "package shop; public record Plain(String name) {}");
        sources.put("shop.OrderAudit", IMPORTS + listener);
        sources.put("shop.OrdersModule", IMPORTS + """
            @Module(providers = {%s})
            public final class OrdersModule {
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
            }
            """.formatted(providers));
        return sources;
    }

    private static Map<String, String> listener(String method) {
        return sources("public class OrderAudit { public OrderAudit() {} " + method + " }", "OrderAudit.class");
    }

    @Test
    void aListenerIsRegisteredInTheWiringWithItsOperationsNameAndAttempts() {
        var compilation = Compilation.compile(sources("""
            public class OrderAudit {
                public OrderAudit() {}
                @OnChange public void any(DocumentChange<Order> change) {}
                @OnChange(value = {Operation.INSERT, Operation.DELETE}, name = "audit-orders", attempts = 5)
                public void some(DocumentChange<Order> change) {}
            }
            """, "OrderAudit.class"));
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.OrdersModule_Wiring");
        assertTrue(wiring.contains("""
            dev.blackmarlin.mongo.ChangeStreams.of(c).listen("orders", shop.Order_Codec.INSTANCE,
                        change -> orderAudit.any(change), "OrderAudit#any", \
            java.util.EnumSet.allOf(dev.blackmarlin.mongo.DocumentChange.Operation.class), 3);"""), wiring);
        assertTrue(wiring.contains("change -> orderAudit.some(change), \"audit-orders\", java.util.EnumSet.of("
            + "dev.blackmarlin.mongo.DocumentChange.Operation.INSERT, dev.blackmarlin.mongo.DocumentChange.Operation.DELETE), 5);"),
            wiring);
    }

    @Test
    void aCodecTurnsAStoredIdIntoTheRecordsIdType() {
        Map<String, String> sources = listener("@OnChange public void audit(DocumentChange<Tag> change) {}");
        sources.put("shop.Tag", IMPORTS + "@Document(\"tags\") public record Tag(@Id java.util.UUID id, String name) {}");
        var compilation = Compilation.compile(sources);
        compilation.assertSucceeded();
        String codec = compilation.generatedSource("shop.Tag_Codec");
        assertTrue(codec.contains("@Override public Object id(Object stored) { return stored == null ? null : "), codec);
        assertTrue(codec.contains("uuid(stored)") || codec.contains("UUID.fromString"), codec);
    }

    @Test
    void aListenerMustBePublicAndNotStatic() {
        Compilation.compile(listener("@OnChange void audit(DocumentChange<Order> change) {}"))
            .assertError("@OnChange method OrderAudit.audit must be public and not static");
        Compilation.compile(listener("@OnChange public static void audit(DocumentChange<Order> change) {}"))
            .assertError("@OnChange method OrderAudit.audit must be public and not static");
    }

    @Test
    void aListenerReturnsVoid() {
        Compilation.compile(listener("@OnChange public String audit(DocumentChange<Order> change) { return null; }"))
            .assertError("returns java.lang.String, but nothing reads it. Make it return void.");
    }

    @Test
    void aListenerTakesOneDocumentChangeOfADocumentRecord() {
        Compilation.compile(listener("@OnChange public void audit(Order order) {}"))
            .assertError("OrderAudit.audit is an @OnChange listener, so it takes one DocumentChange of a @Document record");
        Compilation.compile(listener("@OnChange public void audit(DocumentChange<Order> change, String extra) {}"))
            .assertError("so it takes one DocumentChange of a @Document record");
        Compilation.compile(listener("@SuppressWarnings(\"rawtypes\") @OnChange public void audit(DocumentChange change) {}"))
            .assertError("takes a DocumentChange without its record. Name it");
        Compilation.compile(listener("@OnChange public void audit(DocumentChange<Plain> change) {}"))
            .assertError("listens to changes of Plain, which isn't a record annotated with @Document(\"collection\")",
                "Listen to a @Document record, or add the annotation.");
    }

    @Test
    void aListenerNamesOperationsAndAtLeastOneAttempt() {
        Compilation.compile(listener("@OnChange({}) public void audit(DocumentChange<Order> change) {}"))
            .assertError("names no operations, so it would never run", "leave value out for all of them");
        Compilation.compile(listener("@OnChange(attempts = 0) public void audit(DocumentChange<Order> change) {}"))
            .assertError("attempts is 0; use 1 or more.");
    }

    @Test
    void twoListenersCannotShareAName() {
        Map<String, String> sources = sources("""
            public class OrderAudit {
                public OrderAudit() {}
                @OnChange(name = "orders") public void audit(DocumentChange<Order> change) {}
            }
            """, "OrderAudit.class, OrderMail.class");
        sources.put("shop.OrderMail", IMPORTS + """
            public class OrderMail {
                public OrderMail() {}
                @OnChange(name = "orders") public void mail(DocumentChange<Order> change) {}
            }
            """);
        Compilation.compile(sources).assertError("Two @OnChange listeners are named orders: shop.OrderAudit#audit and shop.OrderMail#mail",
            "Give one another name with @OnChange(name = \"...\")");
    }

    @Test
    void aListenerGoesOnAProviderNotAController() {
        Map<String, String> sources = sources("""
            @Controller("/orders")
            public class OrderAudit {
                public OrderAudit() {}
                @OnChange public void audit(DocumentChange<Order> change) {}
            }
            """, "");
        sources.put("shop.OrdersModule", IMPORTS + """
            @Module(controllers = OrderAudit.class)
            public final class OrdersModule {
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
            }
            """);
        Compilation.compile(sources).assertError("@OnChange goes on a provider, not a controller", "to a service in providers");
    }

    @Test
    void aListenerNoModuleListsIsAWarning() {
        Compilation.compile(sources("""
            public class OrderAudit {
                public OrderAudit() {}
                @OnChange public void audit(DocumentChange<Order> change) {}
            }
            """, "")).assertWarning("OrderAudit has @OnChange methods but no @Module lists it in providers");
    }
}
