package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What your own exceptions mean (ADR 0051): @ErrorStatus and @NotRetryable registrations, ErrorMapper wiring, and the mistakes. */
class ErrorRulesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.errors.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static final String DECLINED = "public class PaymentDeclined extends RuntimeException {}";

    @Test
    void anErrorStatusIsRegisteredBesideItsClass() {
        Compilation c = compile("OrderNotFound", "@ErrorStatus(value = 404, title = \"Order not found\")\n"
                + "public class OrderNotFound extends RuntimeException {}",
            "Orders", "public class Orders {\n@ErrorStatus(value = 409, type = \"https://acme.dev/errors/taken\")\n"
                + "static class Taken extends Exception {}\n}");
        c.assertSucceeded();
        String status = c.generatedSource("shop.OrderNotFound_ErrorRules");
        assertTrue(status.contains("errors.status(OrderNotFound.class, 404, \"\", \"Order not found\");"), status);
        String nested = c.generatedSource("shop.Orders_Taken_ErrorRules");
        assertTrue(nested.contains("errors.status(Orders.Taken.class, 409, \"https://acme.dev/errors/taken\", \"\");"), nested);
        String services = c.resource("META-INF/services/dev.blackmarlin.core.errors.ErrorRules");
        assertTrue(services.contains("shop.OrderNotFound_ErrorRules\nshop.Orders_Taken_ErrorRules"), services);
    }

    @Test
    void aNotRetryableClassIsRegistered() {
        Compilation c = compile("OrderGone", "@NotRetryable\npublic class OrderGone extends RuntimeException {}",
            "Declined", "@ErrorStatus(value = 402, retry = false)\npublic class Declined extends RuntimeException {}");
        c.assertSucceeded();
        String gone = c.generatedSource("shop.OrderGone_ErrorRules");
        assertTrue(gone.contains("errors.notRetryable(OrderGone.class);"), gone);
        assertTrue(!gone.contains("errors.status("), gone);
        String declined = c.generatedSource("shop.Declined_ErrorRules");
        assertTrue(declined.contains("errors.status(Declined.class, 402, \"\", \"\");\n        errors.notRetryable(Declined.class);"),
            declined);
    }

    @Test
    void notRetryableGoesOnAnException() {
        compile("Order", "@NotRetryable\npublic class Order {}")
            .assertError("@NotRetryable goes on an exception class, but Order isn't one. Make it extend RuntimeException (or"
                + " Exception), or remove @NotRetryable.");
    }

    @Test
    void anErrorStatusGoesOnAnException() {
        compile("Order", "@ErrorStatus(404)\npublic class Order {}")
            .assertError("@ErrorStatus goes on an exception class, but Order isn't one. Make it extend RuntimeException (or"
                + " Exception), or remove @ErrorStatus.");
    }

    @Test
    void anErrorStatusIsAnErrorStatus() {
        compile("Moved", "@ErrorStatus(302)\npublic class Moved extends RuntimeException {}")
            .assertError("@ErrorStatus(302) on Moved isn't an error status. Use one from 400 to 599");
    }

    @Test
    void anErrorTypeIsAUri() {
        compile("Taken", "@ErrorStatus(value = 409, type = \"taken order\")\npublic class Taken extends RuntimeException {}")
            .assertError("@ErrorStatus(type = \"taken order\") on Taken isn't a URI.");
    }

    @Test
    void anErrorStatusInsideAPrivateClassFailsTheBuild() {
        compile("Orders", "public class Orders {\n@ErrorStatus(409)\nprivate static class Taken extends RuntimeException {}\n}")
            .assertError("Taken is private, so the generated Taken_ErrorRules beside it can't name it. Make Taken"
                + " package-private or public.");
    }

    @Test
    void aMapperIsRegisteredForTheExceptionItNames() {
        Compilation c = compile("PaymentDeclined", DECLINED,
            "BaseMapper", "public abstract class BaseMapper<E extends Throwable> implements ErrorMapper<E> {}",
            "PaymentErrors", "public class PaymentErrors extends BaseMapper<PaymentDeclined> {\n"
                + "public ErrorAnswer map(PaymentDeclined e) { return ErrorAnswer.status(402); }\n}",
            "AppModule", "@Module(providers = PaymentErrors.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("app.errors().mapper(shop.PaymentDeclined.class, paymentErrors);"), wiring);
    }

    @Test
    void aMapperThatDoesntNameItsExceptionFailsTheBuild() {
        compile("PaymentErrors", "@SuppressWarnings(\"rawtypes\")\npublic class PaymentErrors implements ErrorMapper {\n"
                + "public ErrorAnswer map(Throwable e) { return ErrorAnswer.status(402); }\n}",
            "AppModule", "@Module(providers = PaymentErrors.class)\npublic final class AppModule {}")
            .assertError("PaymentErrors is an ErrorMapper but doesn't say which exception it maps. Write `implements"
                + " ErrorMapper<OrderNotFound>` with the exception class.");
    }

    @Test
    void routesListWhatTheExceptionsTheyDeclareAnswer() {
        Compilation c = compile("OrderNotFound", "@ErrorStatus(value = 404, title = \"Order not found\", type = \"https://acme.dev/e/nf\")\n"
                + "public class OrderNotFound extends RuntimeException {}",
            "PaymentDeclined", DECLINED,
            "CardExpired", "@ErrorStatus(410)\npublic class CardExpired extends PaymentDeclined {}",
            "Gone", "public class Gone extends OrderNotFound {}",
            "PaymentErrors", "public class PaymentErrors implements ErrorMapper<PaymentDeclined> {\n"
                + "public ErrorAnswer map(PaymentDeclined e) { return ErrorAnswer.status(402); }\n}",
            "Orders", "@Public @Controller(\"/orders\")\npublic class Orders {\n"
                + "@Get(\"/{id}\") public String find(@Param String id) throws OrderNotFound, PaymentDeclined, CardExpired, Gone,"
                + " java.io.IOException { return id; }\n"
                + "@Get public String all() { return \"\"; }\n}",
            "OrdersModule", "@Module(controllers = Orders.class)\npublic final class OrdersModule {}",
            "PaymentsModule", "@Module(providers = PaymentErrors.class)\npublic final class PaymentsModule {}");
        c.assertSucceeded();
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"errors\":[{\"exception\":\"shop.OrderNotFound\",\"status\":404,\"title\":\"Order not found\","
            + "\"type\":\"https://acme.dev/e/nf\",\"mapper\":null},"
            + "{\"exception\":\"shop.PaymentDeclined\",\"status\":null,\"title\":null,\"type\":null,\"mapper\":\"shop.PaymentErrors\"},"
            + "{\"exception\":\"shop.CardExpired\",\"status\":410,\"title\":null,\"type\":null,\"mapper\":null},"
            + "{\"exception\":\"shop.Gone\",\"status\":404,\"title\":\"Order not found\",\"type\":\"https://acme.dev/e/nf\",\"mapper\":null}]"),
            metadata);
        assertTrue(metadata.contains("\"stub\":false,\"reads\":[],\"changes\":[],\"errors\":[]}"), "a route that declares nothing: " + metadata);
        assertTrue(!metadata.contains("IOException") && !metadata.contains("\u0000"), metadata);
    }

    @Test
    void twoMappersForOneExceptionFailTheBuild() {
        String mapper = "public class %s implements ErrorMapper<PaymentDeclined> {\n"
            + "public ErrorAnswer map(PaymentDeclined e) { return ErrorAnswer.status(402); }\n}";
        compile("PaymentDeclined", DECLINED, "PaymentErrors", mapper.formatted("PaymentErrors"),
            "OtherErrors", mapper.formatted("OtherErrors"),
            "AppModule", "@Module(providers = {PaymentErrors.class, OtherErrors.class})\npublic final class AppModule {}")
            .assertError("shop.PaymentErrors and shop.OtherErrors both map shop.PaymentDeclined. Keep one of them, or make one"
                + " map a subclass of it.");
    }
}
