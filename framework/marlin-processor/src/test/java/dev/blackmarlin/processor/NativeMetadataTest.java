package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The reflection a native image needs for JSON, written by the processor (ADR 0046, phase 3). */
class NativeMetadataTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.queue.*;
        import java.util.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    @Test
    void recordsEnumsSealedTypesAndPayloadsThatReachJsonAreRegistered() {
        Compilation c = compile(
            "Order", """
                public record Order(String id, Status status, List<Line> lines, Customer.Address[] addresses, Payment payment) {
                    public enum Status { OPEN, PAID }
                }
                """,
            "Line", "public record Line(String sku, int quantity) {}",
            "Customer", "public final class Customer { public record Address(String city) {} }",
            "Payment", "public sealed interface Payment permits Card, Cash {}",
            "Card", "public record Card(String last4) implements Payment {}",
            "Cash", "public record Cash() implements Payment {}",
            "Receipt", "public record Receipt(String email) {}",
            "OrdersController", """
                @Controller("/orders") @Public
                public class OrdersController {
                    @Post public Order create(@Body Order order) { return order; }
                    @Get public Map<String, Optional<Order>> all() { return Map.of(); }
                }
                """,
            "Mailer", "public class Mailer { @Worker(\"receipts\") public void send(Receipt receipt) {} }",
            "AppModule", "@Module(controllers = OrdersController.class, providers = Mailer.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        String entry = ", \"allDeclaredFields\": true, \"allDeclaredMethods\": true, \"allDeclaredConstructors\": true}";
        StringBuilder expected = new StringBuilder("{\n  \"reflection\": [\n");
        String[] types = {"shop.Card", "shop.Cash", "shop.Customer$Address", "shop.Line", "shop.Order", "shop.Order$Status",
            "shop.Payment", "shop.Receipt"};
        for (int i = 0; i < types.length; i++) {
            expected.append("    {\"type\": \"").append(types[i]).append('"').append(entry).append(i < types.length - 1 ? ",\n" : "\n");
        }
        expected.append("  ]\n}\n");
        assertEquals(expected.toString(), c.resource("META-INF/native-image/marlin/shop/reachability-metadata.json"));
    }

    @Test
    void anAppWithoutJsonTypesWritesNone() {
        Compilation c = compile(
            "HelloController", "@Controller(\"/hello\") @Public\npublic class HelloController { @Get public String hi() { return \"hi\"; } }",
            "AppModule", "@Module(controllers = HelloController.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        assertFalse(Files.exists(c.classOutputPath().resolve("META-INF/native-image")), "nothing to register");
    }
}
