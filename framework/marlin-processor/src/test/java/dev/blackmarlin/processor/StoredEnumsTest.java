package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Stored enum values (ADR 0030): the generated mapping, its use in repositories, and each build error. */
class StoredEnumsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Query;
        import java.util.*;
        """;

    private static final String STATUS = """
        public enum OrderStatus {
            @Stored("P") PENDING("Waiting for payment"),
            @Stored("S") SHIPPED("In transit"),
            @Stored("D") DELIVERED("Completed");

            private final String description;

            OrderStatus(String description) {
                this.description = description;
            }

            public String description() {
                return description;
            }
        }
        """;

    private static final String ORDER = """
        @Table("orders")
        public record Order(@Id UUID id, String customerEmail, OrderStatus status) {
        }
        """;

    private static final String ORDERS = """
        @Repository
        public interface Orders extends CrudRepository<Order, UUID> {

            List<Order> findByStatus(OrderStatus status);

            List<Order> findByStatusIn(List<OrderStatus> statuses);

            @Query("status = :status and customer_email = :email")
            List<Order> forCustomer(OrderStatus status, String email);

            @Query("status = any(:statuses)")
            List<Order> inAny(List<OrderStatus> statuses);
        }
        """;

    private static Compilation compile(String status, String order, String orders) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.OrderStatus", IMPORTS + status);
        if (order != null) {
            sources.put("shop.Order", IMPORTS + order);
            sources.put("shop.Orders", IMPORTS + orders);
        }
        return Compilation.compile(sources);
    }

    @Test
    void theMappingIsGeneratedAsSwitches() throws Exception {
        Compilation compilation = compile(STATUS, null, null);
        compilation.assertSucceeded();
        String mapping = compilation.generatedSource("shop.OrderStatus_Stored");
        assertTrue(mapping.contains("public static String code(shop.OrderStatus value) {"), mapping);
        assertTrue(mapping.contains("            case SHIPPED -> \"S\";"), mapping);
        assertTrue(mapping.contains("            case \"S\" -> shop.OrderStatus.SHIPPED;"), mapping);

        Class<?> type = compilation.load("shop.OrderStatus_Stored");
        Class<?> status = compilation.load("shop.OrderStatus");
        Object shipped = status.getField("SHIPPED").get(null);
        assertEquals("S", type.getMethod("code", status).invoke(null, shipped));
        assertEquals(shipped, type.getMethod("of", String.class).invoke(null, "S"));
        assertEquals(null, type.getMethod("code", status).invoke(null, (Object) null));
        InvocationTargetException unknown = assertThrows(InvocationTargetException.class,
            () -> type.getMethod("of", String.class).invoke(null, "X"));
        assertEquals("OrderStatus has no constant stored as X. Stored values: [P, S, D].", unknown.getCause().getMessage());
    }

    @Test
    void repositoriesReadWriteAndCompareTheStoredValues() {
        Compilation compilation = compile(STATUS, ORDER, ORDERS);
        compilation.assertSucceeded();
        String impl = compilation.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("shop.OrderStatus_Stored.read(row, "), impl);
        assertTrue(impl.contains("shop.OrderStatus_Stored.code(row.status())"), "insert and update: " + impl);
        assertTrue(impl.contains("shop.OrderStatus_Stored.code(status)"), "findByStatus and @Query: " + impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Sql.array(\"text\", shop.OrderStatus_Stored.codes(statuses))"), impl);
        String meta = compilation.generatedSource("shop.Order_");
        assertTrue(meta.contains("shop.OrderStatus::valueOf, shop.OrderStatus_Stored::code,\n"
            + "            (row, c) -> shop.OrderStatus_Stored.read(row, c));"), "select() conditions: " + meta);
    }

    @Test
    void wholeNumbersAreStoredAsNumbers() throws Exception {
        String priority = """
            public enum OrderStatus {
                @Stored("1") PENDING,
                @Stored("2") SHIPPED,
                @Stored("10") DELIVERED
            }
            """;
        Compilation compilation = compile(priority, ORDER, ORDERS);
        compilation.assertSucceeded();
        String mapping = compilation.generatedSource("shop.OrderStatus_Stored");
        assertTrue(mapping.contains("public static Integer code(shop.OrderStatus value) {"), mapping);
        assertTrue(mapping.contains("int value = row.getInt(column);"), mapping);
        String impl = compilation.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("dev.blackmarlin.data.Sql.array(\"smallint\", shop.OrderStatus_Stored.codes(statuses))"), impl);
        Class<?> status = compilation.load("shop.OrderStatus");
        assertEquals(10, compilation.load("shop.OrderStatus_Stored").getMethod("code", status)
            .invoke(null, status.getField("DELIVERED").get(null)));
    }

    @Test
    void enumsWithoutStoredKeepTheirNames() {
        Compilation compilation = compile("public enum OrderStatus { PENDING, SHIPPED }\n", ORDER, ORDERS);
        compilation.assertSucceeded();
        String impl = compilation.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("dev.blackmarlin.data.Columns.enumValue(row, "), impl);
        assertTrue(!impl.contains("_Stored"), impl);
    }

    @Test
    void everyConstantNeedsAValue() {
        compile("""
            public enum OrderStatus {
                @Stored("P") PENDING,
                SHIPPED,
                CANCELLED
            }
            """, ORDER, ORDERS)
            .assertError("OrderStatus.SHIPPED, OrderStatus.CANCELLED have no @Stored value, but the other constants do.",
                "Add @Stored(\"...\") to each");
    }

    @Test
    void twoConstantsCantShareAValue() {
        compile("""
            public enum OrderStatus {
                @Stored("P") PENDING,
                @Stored("S") SHIPPED,
                @Stored("S") SENT
            }
            """, null, null)
            .assertError("OrderStatus.SHIPPED and OrderStatus.SENT are all stored as \"S\"", "Give each its own value.");
    }

    @Test
    void aValueCantBeBlank() {
        compile("""
            public enum OrderStatus {
                @Stored(" ") PENDING,
                @Stored("S") SHIPPED
            }
            """, null, null)
            .assertError("OrderStatus.PENDING is stored as \" \".", "Use a value without spaces at the ends");
    }

    // ---------------------------------------------------------------- @StoredLowercase (ADR 0102)

    private static final String STATE = """
        package domain;

        public enum RunState {
            PENDING("pending"),
            WAITING_HUMAN("waiting_human");

            private final String wire;

            RunState(String wire) {
                this.wire = wire;
            }

            public String wire() {
                return wire;
            }
        }
        """;

    private static final String RUN = """
        @StoredLowercase(domain.RunState.class)
        @Table("runs")
        public record Run(@Id UUID id, domain.RunState state) {
        }
        """;

    private static final String RUNS = """
        @Repository
        public interface Runs extends CrudRepository<Run, UUID> {

            List<Run> findByState(domain.RunState state);
        }
        """;

    private static Compilation compileRuns(String state, String run) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("domain.RunState", state);
        sources.put("shop.Run", IMPORTS + run);
        sources.put("shop.Runs", IMPORTS + RUNS);
        return Compilation.compile(sources);
    }

    @Test
    void anEnumWithoutMarlinIsStoredByItsLowercaseNames() throws Exception {
        Compilation compilation = compileRuns(STATE, RUN);
        compilation.assertSucceeded();
        String mapping = compilation.generatedSource("domain.RunState_Stored");
        assertTrue(mapping.contains("from {@code @StoredLowercase}: each name in lowercase"), mapping);
        assertTrue(mapping.contains("case WAITING_HUMAN -> \"waiting_human\";"), mapping);
        String impl = compilation.generatedSource("shop.Runs_Impl");
        assertTrue(impl.contains("domain.RunState_Stored.read(row, "), impl);
        assertTrue(impl.contains("domain.RunState_Stored.code(state)"), "findByState: " + impl);
        Class<?> state = compilation.load("domain.RunState");
        assertEquals("waiting_human", compilation.load("domain.RunState_Stored").getMethod("code", state)
            .invoke(null, state.getField("WAITING_HUMAN").get(null)));
    }

    @Test
    void anEnumHasOneStoredForm() {
        String annotated = """
            package domain;

            public enum RunState {
                @dev.blackmarlin.data.Stored("P") PENDING,
                @dev.blackmarlin.data.Stored("W") WAITING_HUMAN
            }
            """;
        compileRuns(annotated, RUN).assertError(
            "RunState is named in @StoredLowercase, but its constants have @Stored values too.",
            "remove RunState.class from @StoredLowercase, or the @Stored values.");
    }

    @Test
    void lowercaseNamesMustDiffer() {
        String clash = """
            package domain;

            public enum RunState { OPEN, Open }
            """;
        compileRuns(clash, RUN).assertError("RunState.OPEN and RunState.Open are all stored as \"open\"",
            "Give each its own value.");
    }
}
