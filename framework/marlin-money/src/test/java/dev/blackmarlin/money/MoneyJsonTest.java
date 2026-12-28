package dev.blackmarlin.money;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Money in JSON: a string amount, or minor units for the whole app, with errors naming the field. */
class MoneyJsonTest {

    record Order(Money total, List<Money> lines, Currency currency) {
    }

    record Deposit(@InCurrency("NGN") Money amount) {
    }

    @AfterEach
    void decimalStringsAgain() {
        MoneyJson.mode(MoneyJson.Mode.DECIMAL_STRING);
    }

    @Test
    void theAmountIsAString() {
        Order order = new Order(Money.of("1250", "NGN"), List.of(Money.of("500", "JPY")), Currency.of("NGN"));
        String json = Json.write(order);
        assertEquals("{\"total\":{\"amount\":\"1250.00\",\"currency\":\"NGN\"},\"lines\":[{\"amount\":\"500\","
            + "\"currency\":\"JPY\"}],\"currency\":\"NGN\"}", json);
        assertEquals(order, Json.read(json, Order.class));
    }

    @Test
    void readingAcceptsANumberWithTheCurrencysDecimals() {
        Order order = Json.read("{\"total\":{\"amount\":1250.5,\"currency\":\"ngn\"}}", Order.class);
        assertEquals(Money.of("1250.50", "NGN"), order.total());
        assertEquals("total: amount 12.345 has 3 decimals, but NGN has 2", error("{\"total\":{\"amount\":\"12.345\",\"currency\":\"NGN\"}}"));
        assertEquals("total: amount must be a number such as \"1250.00\"; got \"12,00\"",
            error("{\"total\":{\"amount\":\"12,00\",\"currency\":\"NGN\"}}"));
        assertEquals("total: currency is required", error("{\"total\":{\"amount\":\"12\"}}"));
        assertEquals("total: amount is required", error("{\"total\":{\"currency\":\"NGN\"}}"));
        assertEquals("total: must be an object with an amount and a currency, such as {\"amount\": \"1250.00\", \"currency\":"
            + " \"NGN\"}", error("{\"total\":\"12.00\"}"));
        assertEquals("lines[1]: currency \"XYZ\" isn't an ISO 4217 currency or one this app declares. Use a code such as NGN,"
            + " USD or EUR, or declare it in config: marlin.money.currencies.XYZ.scale: 2",
            error("{\"lines\":[{\"amount\":\"1\",\"currency\":\"NGN\"},{\"amount\":\"1\",\"currency\":\"XYZ\"}]}"));
        assertEquals("currency: \"EURO\" isn't an ISO 4217 currency or one this app declares. Use a code such as NGN, USD or"
            + " EUR, or declare it in config: marlin.money.currencies.EURO.scale: 2", error("{\"currency\":\"EURO\"}"));
    }

    @Test
    void aFieldInOneCurrencyTakesTheBareAmount() {
        assertEquals(Money.of("1250", "NGN"), Json.read("{\"amount\":\"1250\"}", Deposit.class).amount());
        assertEquals(Money.of("1250", "NGN"), Json.read("{\"amount\":{\"amount\":\"1250\"}}", Deposit.class).amount());
        JsonException other = assertThrows(JsonException.class,
            () -> Json.read("{\"amount\":{\"amount\":\"1\",\"currency\":\"USD\"}}", Deposit.class));
        assertEquals("amount: currency must be NGN, the currency this field takes; got USD", other.getMessage());
    }

    @Test
    void minorUnitsAreOneSettingForTheWholeApp() {
        MoneyJson.mode(MoneyJson.Mode.MINOR_UNITS);
        assertEquals("{\"total\":{\"amount\":125000,\"currency\":\"NGN\"},\"lines\":[],\"currency\":null}",
            Json.write(new Order(Money.of("1250", "NGN"), List.of(), null)));
        assertEquals(Money.of("1250", "NGN"), Json.read("{\"total\":{\"amount\":125000,\"currency\":\"NGN\"}}", Order.class).total());
        assertEquals("total: amount must be a whole number of NGN minor units, such as 125000; got 1250.5",
            error("{\"total\":{\"amount\":1250.5,\"currency\":\"NGN\"}}"));
    }

    private static String error(String json) {
        return assertThrows(JsonException.class, () -> Json.read(json, Order.class)).getMessage();
    }
}
