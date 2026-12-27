package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Builder and @With on records (ADR 0067): what they generate, how it behaves, and each build error. */
class RecordBuildersTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.validation.NotNull;
        import java.math.BigDecimal;
        import java.util.*;
        """;

    private static Compilation compile(String... namesAndSources) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndSources.length; i += 2) {
            sources.put(namesAndSources[i], IMPORTS + namesAndSources[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static String run(Compilation compilation) throws Exception {
        compilation.assertSucceeded();
        return (String) compilation.load("shop.Use").getMethod("run").invoke(null);
    }

    private static final String ORDER = """
        @Builder @With
        public record Order(UUID id, @NotNull String customer, Status status, List<String> lines, int quantity)
                implements OrderWith {
            public enum Status { NEW, PAID }

            public Order {
                if (status == null) {
                    status = Status.NEW;
                }
            }
        }
        """;

    @Test
    void buildersWithersAndToBuilderUseTheCanonicalConstructor() throws Exception {
        String use = """
            public class Use {
                public static String run() {
                    Order order = OrderBuilder.builder().customer("Ada").quantity(2).build();
                    Order paid = order.withStatus(Order.Status.PAID);
                    Order more = paid.toBuilder().quantity(5).lines(List.of("tea")).build();
                    Order copy = OrderBuilder.from(more).build();
                    return order.status() + " " + order.lines() + " " + order.quantity() + " | "
                        + paid.status() + " " + paid.customer() + " | "
                        + more.quantity() + " " + more.lines() + " " + copy.equals(more) + " " + order.status().equals(paid.status());
                }
            }
            """;
        Compilation compilation = compile("shop.Order", ORDER, "shop.Use", use);
        assertEquals("NEW [] 2 | PAID Ada | 5 [tea] true false", run(compilation));
        String builder = compilation.generatedSource("shop.OrderBuilder");
        assertTrue(builder.contains("public final class OrderBuilder"), builder);
        assertTrue(builder.contains("return new shop.Order(id, customer, status, lines == null ? java.util.List.of() : lines, quantity);"),
            builder);
        String with = compilation.generatedSource("shop.OrderWith");
        assertTrue(with.contains("public interface OrderWith"), with);
        assertTrue(with.contains("default shop.Order withStatus(shop.Order.Status status) {"), with);
    }

    @Test
    void aNotNullComponentLeftUnsetFailsBuildNamingTheCall() throws Exception {
        String use = """
            public class Use {
                public static String run() {
                    try {
                        OrderBuilder.builder().quantity(1).build();
                        return "built";
                    } catch (IllegalStateException e) {
                        return e.getMessage();
                    }
                }
            }
            """;
        assertEquals("Order.customer is @NotNull: call customer(...) before build().", run(compile("shop.Order", ORDER, "shop.Use", use)));
    }

    @Test
    void eitherAnnotationWorksAlone() throws Exception {
        String built = """
            @Builder
            public record Line(String sku, int count) {
            }
            """;
        String withed = """
            @With
            record Price(BigDecimal amount, String currency) implements PriceWith {
            }
            """;
        String use = """
            public class Use {
                public static String run() {
                    Line line = LineBuilder.builder().sku("tea").count(3).build();
                    Price price = new Price(BigDecimal.ONE, "EUR").withCurrency("NGN");
                    return line + " " + price;
                }
            }
            """;
        Compilation compilation = compile("shop.Line", built, "shop.Price", withed, "shop.Use", use);
        assertEquals("Line[sku=tea, count=3] Price[amount=1, currency=NGN]", run(compilation));
        assertFalse(compilation.hasClass("shop.LineWith"));
        assertFalse(compilation.hasClass("shop.PriceBuilder"));
        assertTrue(compilation.generatedSource("shop.PriceWith").contains("\ninterface PriceWith {"),
            "a package-private record gets a package-private interface");
    }

    @Test
    void genericAndNestedRecordsKeepTheirTypeParametersAndGetPrefixedNames() throws Exception {
        String shop = """
            public class Shop {
                @Builder @With
                public record Page<T extends Comparable<T>>(List<T> items, int total) implements ShopPageWith<T> {
                }
            }
            """;
        String use = """
            public class Use {
                public static String run() {
                    Shop.Page<String> page = ShopPageBuilder.<String>builder().total(2).items(List.of("a", "b")).build();
                    Shop.Page<String> next = page.withTotal(3);
                    Shop.Page<String> empty = ShopPageBuilder.<String>builder().build();
                    return next.items() + " " + next.total() + " " + empty.items() + " " + next.toBuilder().build().equals(next);
                }
            }
            """;
        Compilation compilation = compile("shop.Shop", shop, "shop.Use", use);
        assertEquals("[a, b] 3 [] true", run(compilation));
        String builder = compilation.generatedSource("shop.ShopPageBuilder");
        assertTrue(builder.contains("public final class ShopPageBuilder<T extends java.lang.Comparable<T>>"), builder);
        assertTrue(builder.contains("public static <T extends java.lang.Comparable<T>> ShopPageBuilder<T> builder()"), builder);
    }

    @Test
    void aConfigRecordMayHaveDefaultsAndABuilder() {
        String settings = """
            @Config("shop")
            @Builder
            public record ShopSettings(@Default("10") int pageSize) {
            }
            """;
        compile("shop.ShopSettings", settings).assertSucceeded();
    }

    // ---------------------------------------------------------------- build errors

    @Test
    void onAClassItFailsTheBuild() {
        compile("shop.Order", """
            @Builder
            public class Order {
            }
            """).assertError("@Builder goes on records, and Order is a class.", "Make Order a record, or remove @Builder.");
        compile("shop.Status", """
            @Builder @With
            public enum Status { NEW }
            """).assertError("@Builder and @With go on records, and Status is an enum.");
    }

    @Test
    void onAPrivateRecordItFailsTheBuild() {
        compile("shop.Shop", """
            public class Shop {
                @Builder
                private record Order(String customer) {
                }
            }
            """).assertError("Order is private, so the classes @Builder generates can't reach it.", "Make it package-private");
        compile("shop.Shop", """
            public class Shop {
                private static class Inner {
                    @With
                    record Order(String customer) implements ShopInnerOrderWith {
                    }
                }
            }
            """).assertError("Order's enclosing class Inner is private");
    }

    @Test
    void withWithoutImplementsFailsTheBuildWithTheClause() {
        compile("shop.Order", """
            @With
            public record Order(String customer) {
            }
            """).assertError("Order has @With, so it implements OrderWith",
                "record Order(...) implements OrderWith { }", "Or run `marlin g with Order`.");
        compile("shop.Page", """
            @With
            public record Page<T>(List<T> items) {
            }
            """).assertError("record Page<T>(...) implements PageWith<T> { }");
    }

    @Test
    void defaultOnABuilderRecordFailsTheBuildPointingToTheCompactConstructor() {
        compile("shop.Order", """
            @Builder
            public record Order(@Default("NEW") String status) {
            }
            """).assertError("@Default on Order.status is config text, for @Config records.",
                "set the default in its compact constructor: public Order { if (status == null) status = ...; }");
    }

    @Test
    void defaultOnAPrimitiveSaysToUseItsWrapperType() {
        compile("shop.Order", """
            @Builder
            public record Order(@Default("1") int quantity) {
            }
            """).assertError("@Default on Order.quantity is config text, for @Config records. Make it Integer, so an unset"
                + " value is null, and set the default in its compact constructor: public Order { if (quantity == null)"
                + " quantity = ...; }");
    }

    @Test
    void aClassAlreadyNamedLikeTheBuilderFailsTheBuild() {
        compile("shop.Order", """
            @Builder
            public record Order(String customer) {
            }
            """, "shop.OrderBuilder", """
            public class OrderBuilder {
            }
            """).assertError("shop.OrderBuilder already exists", "Rename that class, or remove the annotation from Order.");
    }
}
