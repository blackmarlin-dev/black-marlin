package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The modular-monolith rule: classes in {@code <module>.internal} stay inside their module. */
class ModuleBoundariesTest {

    private static final String HEADER = "import dev.blackmarlin.annotations.*;\nimport dev.blackmarlin.annotations.Module;\n";

    /** A payments module with an api and an internal package, used by an orders module. */
    private static Map<String, String> app(String paymentsModule, String ordersModule) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("app.AppModule", "package app;\n" + HEADER
            + "@Module(imports = {app.payments.PaymentsModule.class, app.orders.OrdersModule.class})\n"
            + "public final class AppModule {}");
        sources.put("app.payments.PaymentsModule", "package app.payments;\n" + HEADER
            + "import app.payments.api.PaymentsService;\nimport app.payments.internal.PaymentsRepository;\n"
            + paymentsModule + "\npublic final class PaymentsModule {}");
        sources.put("app.payments.api.PaymentsService", "package app.payments.api;\n" + HEADER
            + "import app.payments.internal.PaymentsRepository;\n"
            + "@Injectable public class PaymentsService {\n"
            + "    public PaymentsService(PaymentsRepository repository) {}\n}");
        sources.put("app.payments.internal.PaymentsRepository", "package app.payments.internal;\n" + HEADER
            + "@Injectable public class PaymentsRepository {}");
        sources.put("app.orders.OrdersModule", "package app.orders;\n" + HEADER
            + "import app.payments.PaymentsModule;\nimport app.payments.internal.PaymentsRepository;\n"
            + ordersModule + "\npublic final class OrdersModule {}");
        sources.put("app.orders.OrdersService", "package app.orders;\n" + HEADER
            + "import app.payments.api.PaymentsService;\n"
            + "@Injectable public class OrdersService {\n"
            + "    public OrdersService(PaymentsService payments) {}\n}");
        return sources;
    }

    private static final String PAYMENTS = "@Module(providers = {PaymentsService.class, PaymentsRepository.class},"
        + " exports = PaymentsService.class)";
    private static final String ORDERS = "@Module(imports = PaymentsModule.class, providers = OrdersService.class)";

    @Test
    void modulesUsingEachOthersApiCompile() {
        Compilation c = Compilation.compile(app(PAYMENTS, ORDERS));
        assertTrue(c.succeeded(), c.errors().toString());
    }

    @Test
    void aModuleCannotExportItsInternalClasses() {
        Compilation c = Compilation.compile(app(
            "@Module(providers = {PaymentsService.class, PaymentsRepository.class},"
                + " exports = {PaymentsService.class, PaymentsRepository.class})",
            ORDERS));
        assertFalse(c.succeeded());
        assertTrue(c.errors().stream().anyMatch(e -> e.contains("PaymentsModule exports PaymentsRepository from its internal"
            + " package. Move PaymentsRepository to the module's api package, or remove it from exports.")), c.errors().toString());
    }

    @Test
    void anotherModuleCannotListAnInternalClass() {
        Compilation c = Compilation.compile(app(PAYMENTS,
            "@Module(imports = PaymentsModule.class, providers = {OrdersService.class, PaymentsRepository.class})"));
        assertFalse(c.succeeded());
        assertTrue(c.errors().stream().anyMatch(e -> e.contains("OrdersModule lists PaymentsRepository, which is internal to"
            + " PaymentsModule. Import PaymentsModule and use what it exports")), c.errors().toString());
    }

    @Test
    void internalPackagesWithoutAModuleAreOrdinaryPackages() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("app.AppModule", "package app;\n" + HEADER
            + "@Module(providers = lib.internal.Helper.class)\npublic final class AppModule {}");
        sources.put("lib.internal.Helper", "package lib.internal;\n" + HEADER + "@Injectable public class Helper {}");
        Compilation c = Compilation.compile(sources);
        assertTrue(c.succeeded(), c.errors().toString());
    }
}
