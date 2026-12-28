package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Mapper (ADR 0091): the generated constructor calls, run, and the mistakes the build catches. */
class MappersTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import java.math.BigDecimal;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String RECORDS = """
        enum Status { OPEN, PAID }
        enum StatusDto { OPEN, PAID, REFUNDED }
        record Customer(String name, Address address) {}
        record Address(String city) {}
        record AddressDto(String city) {}
        record Line(String sku, int quantity) {}
        record LineDto(String sku, int quantity) {}
        record Order(String id, Customer customer, Status status, BigDecimal total, List<Line> lines, String notes, int version) {}
        record OrderDto(String id, String customerName, String city, StatusDto status, BigDecimal total, List<LineDto> lines) {}
        record NewOrder(Customer customer, BigDecimal total, List<Line> lines, Optional<String> notes) {}
        record OrderPatch(BigDecimal total, Optional<String> notes, Status status) {}
        """;

    private static Compilation compile(String mapper, String... more) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Records", IMPORTS + "final class Records {}\n" + RECORDS);
        sources.put("shop.OrderMapper", IMPORTS + mapper);
        for (int i = 0; i < more.length; i += 2) {
            sources.put("shop." + more[i], IMPORTS + more[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static final String MAPPER = """
        @Mapper
        public interface OrderMapper {

            @Mapping(target = "customerName", from = "customer.name")
            @Mapping(target = "city", from = "customer.address.city")
            OrderDto toDto(Order order);

            List<OrderDto> toDtos(List<Order> orders);

            LineDto toDto(Line line);

            @Mapping(target = "status", constant = "OPEN")
            @Mapping(target = "notes", using = "trimmed")
            @Mapping(target = "version", ignore = true)
            Order toEntity(NewOrder request, String id);

            @Mapping(target = "id", ignore = true)
            Order update(Order existing, OrderPatch patch);

            default String trimmed(Optional<String> notes) {
                return notes.map(String::strip).orElse("");
            }
        }
        """;

    @Test
    void eachMethodIsAConstructorCallThatRuns() throws Exception {
        Compilation c = compile(MAPPER, "Check", """
            public final class Check {
                public static String run() {
                    OrderMapper mapper = new OrderMapper_Impl();
                    var order = new Order("7", new Customer("Ada", new Address("Lagos")), Status.PAID, new BigDecimal("12.50"),
                        List.of(new Line("A-1", 2)), "gift", 3);
                    var dto = mapper.toDto(order);
                    var created = mapper.toEntity(new NewOrder(new Customer("Bo", null), BigDecimal.ONE, List.of(),
                        Optional.of("  rush  ")), "8");
                    var patched = mapper.update(order, new OrderPatch(null, Optional.of("wrap it"), Status.OPEN));
                    return dto + "|" + mapper.toDtos(List.of(order)).size() + "|" + created + "|" + patched + "|"
                        + mapper.toDto((Order) null) + "|" + mapper.update(order, null).equals(order);
                }
            }
            """);
        c.assertSucceeded();
        Object out = c.load("shop.Check").getMethod("run").invoke(null);
        assertEquals("OrderDto[id=7, customerName=Ada, city=Lagos, status=PAID, total=12.50, lines=[LineDto[sku=A-1, quantity=2]]]"
            + "|1|Order[id=8, customer=Customer[name=Bo, address=null], status=OPEN, total=1, lines=[], notes=rush, version=0]"
            + "|Order[id=7, customer=Customer[name=Ada, address=Address[city=Lagos]], status=OPEN, total=12.50,"
            + " lines=[Line[sku=A-1, quantity=2]], notes=wrap it, version=3]|null|true", out);
        String impl = c.generatedSource("shop.OrderMapper_Impl");
        assertTrue(impl.contains("public final class OrderMapper_Impl implements shop.OrderMapper {"), impl);
        assertTrue(impl.contains("        return new shop.OrderDto(\n            order.id(),\n"
            + "            fromCustomerName(order.customer()),\n            fromCustomerAddressCity(order.customer()),\n"
            + "            toStatusDto(order.status()),"), impl);
        assertTrue(impl.contains("            case PAID -> shop.StatusDto.PAID;"), impl);
        assertTrue(impl.contains("patch.total() != null ? patch.total() : existing.total()"), impl);
        assertTrue(impl.contains("patch.notes() != null && patch.notes().isPresent() ? patch.notes().get() : existing.notes()"), impl);
    }

    @Test
    void modulesListMappersInProviders() {
        Compilation c = compile(MAPPER, "Orders", "public class Orders {\npublic Orders(OrderMapper mapper) {}\n}",
            "AppModule", "@Module(providers = {OrderMapper.class, Orders.class})\npublic final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("new shop.OrderMapper_Impl()"), wiring);
    }

    @Test
    void aMapperIsAnInterface() {
        compile("@Mapper public abstract class OrderMapper {}")
            .assertError("@Mapper goes on an interface; Black Marlin writes the class. Make OrderMapper an interface.");
        compile("@Mapper public interface OrderMapper<T> {}").assertError("Mapper OrderMapper can't have type parameters");
    }

    @Test
    void aMethodMapsFromSomethingToARecord() {
        compile("@Mapper public interface OrderMapper { OrderDto toDto(); }")
            .assertError("OrderMapper.toDto takes nothing to map from. Give it the record it maps, such as toDto(Order order).");
        compile("@Mapper public interface OrderMapper { String name(Order order); }")
            .assertError("OrderMapper.name returns String, but a mapper method returns a record, or a List or Set of records.");
        compile("@Mapper public interface OrderMapper { <T> LineDto toDto(T line); }")
            .assertError("OrderMapper.toDto has type parameters");
        compile("@Mapper public interface OrderMapper { List<LineDto> toDtos(Line line); }")
            .assertError("OrderMapper.toDtos returns a List, so it takes one List, Set or other Collection");
    }

    @Test
    void everyComponentIsFilled() {
        compile("@Mapper public interface OrderMapper { OrderDto toDto(Order order); }")
            .assertError("OrderMapper.toDto: nothing fills OrderDto.customerName. Add a parameter named customerName, or a"
                + " component of that name to Order, or @Mapping(target = \"customerName\", from = \"...\"), with constant ="
                + " or ignore = true instead of from.");
    }

    @Test
    void twoSourcesWithTheSameComponentNeedAChoice() {
        compile("@Mapper public interface OrderMapper { LineDto toDto(Line line, LineDto old); }")
            .assertError("OrderMapper.toDto: line.sku and old.sku could both fill sku. Say which with"
                + " @Mapping(target = \"sku\", from = \"line.sku\").");
    }

    @Test
    void mappingsAreChecked() {
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"skew\", from = \"sku\") LineDto toDto(Line line); }")
            .assertError("@Mapping(target = \"skew\") names no component of LineDto. Its components are sku, quantity.");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"sku\", from = \"sku\") @Mapping(target = \"sku\","
            + " constant = \"x\") LineDto toDto(Line line); }").assertError("OrderMapper.toDto has two @Mapping(target = \"sku\")");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"sku\", from = \"sku\", constant = \"x\")"
            + " LineDto toDto(Line line); }").assertError("says how to fill it with one of from, constant and ignore = true");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"sku\") LineDto toDto(Line line); }")
            .assertError("says how to fill it with one of from, constant and ignore = true");
    }

    @Test
    void pathsAreChecked() {
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"city\", from = \"customer.adress.city\")"
            + " AddressDto toDto(Order customerOrder, Customer customer); }")
            .assertError("from = \"customer.adress.city\": Customer has no component adress. Its components are name, address.");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"city\", from = \"customer.name.first\")"
            + " AddressDto toDto(Customer customer); }")
            .assertError("from = \"customer.name.first\" goes into name, which is String, not a record. End the path there.");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"city\", from = \"shopper.name\")"
            + " AddressDto toDto(Order order); }")
            .assertError("from = \"shopper.name\" starts with shopper, which is neither a parameter nor a component of Order.");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"city\", from = \"customer..name\")"
            + " AddressDto toDto(Order order); }").assertError("from = \"customer..name\" isn't a path.");
    }

    @Test
    void conversionsTheBuildCantMakeAreErrors() {
        compile("@Mapper public interface OrderMapper { record Count(String sku, String quantity) {}\n Count toCount(Line line); }")
            .assertError("OrderMapper.toCount: quantity is int, and the record needs String. Convert it with a default method in"
                + " OrderMapper and @Mapping(target = \"quantity\", using = \"...\").");
        compile("@Mapper public interface OrderMapper { record S(StatusDto status) {}\n record T(Status status) {}\n T toT(S s); }")
            .assertError("OrderMapper.toT: StatusDto.REFUNDED has no constant of the same name in Status.");
        compile("@Mapper public interface OrderMapper { record A(Address address) {}\n record B(AddressDto address) {}\n B toB(A a); }")
            .assertError("OrderMapper.toB: address is Address, and the record needs AddressDto. Add a method to OrderMapper:"
                + " AddressDto toAddressDto(Address address);");
    }

    @Test
    void constantsAndUsingAreChecked() {
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"quantity\", constant = \"two\") LineDto toDto(Line line); }")
            .assertError("constant = \"two\" isn't a int, the type of quantity. Write it as one, such as constant = \"1\".");
        compile("@Mapper public interface OrderMapper { record S(Status status) {}\n @Mapping(target = \"status\", constant = \"LOST\")"
            + " S toS(Line line); }").assertError("constant = \"LOST\" isn't a constant of Status. Use one of OPEN, PAID.");
        compile("@Mapper public interface OrderMapper { @Mapping(target = \"sku\", using = \"upper\") LineDto toDto(Line line); }")
            .assertError("using = \"upper\" needs a default or static method upper(String value) in OrderMapper.");
    }

    @Test
    void patchesAreChecked() {
        compile("@Mapper public interface OrderMapper { record P(int version) {}\n Order update(Order existing, P patch); }")
            .assertError("OrderMapper.update: P.version is int, so a patch can't leave it out. Make it java.lang.Integer");
        compile("@Mapper public interface OrderMapper { record P(String note) {}\n Order update(Order existing, P patch); }")
            .assertError("OrderMapper.update: P.note matches no component of Order, so the patch could never apply it.");
    }

    @Test
    void unreadSourceComponentsCanBeErrors() {
        compile("@Mapper(unread = Mapper.Unread.ERROR) public interface OrderMapper { record S(String sku) {}\n S toS(Line line); }")
            .assertError("OrderMapper.toS doesn't read Line.quantity, and OrderMapper is @Mapper(unread = ERROR).");
        compile("@Mapper public interface OrderMapper { record S(String sku) {}\n S toS(Line line); }").assertSucceeded();
    }

    @Test
    void aMapperInControllersIsAnError() {
        compile(MAPPER, "AppModule", "@Module(controllers = OrderMapper.class)\npublic final class AppModule {}")
            .assertError("OrderMapper is a @Mapper, so it goes in providers, not controllers.");
    }
}
