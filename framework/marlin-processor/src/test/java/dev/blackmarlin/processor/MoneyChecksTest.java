package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Money in request bodies (ADR 0083): the checks generated for it, and the mistakes the build catches. */
class MoneyChecksTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.money.*;
        import dev.blackmarlin.validation.*;
        import java.math.BigDecimal;
        """;

    private static Compilation body(String components) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Pay.class) public final class AppModule {}");
        sources.put("shop.Pay", IMPORTS + """
            @Public @Controller("/pay")
            public class Pay {
                public record Payment(%s) {}

                @Post public Payment pay(@Body Payment payment) { return payment; }
            }
            """.formatted(components));
        return Compilation.compile(sources);
    }

    @Test
    void moneyChecksCallMoneyCheckAndMetadataHasTheCurrencies() {
        Compilation c = body("@Positive @MinMoney(\"1.00\") @Currencies({\"NGN\", \"USD\"}) Money amount, @InCurrency(\"NGN\") Money fee,"
            + " @NotNull Money tip");
        c.assertSucceeded();
        String validator = c.generatedSource("shop.Pay_Payment_Validator");
        assertTrue(validator.contains("dev.blackmarlin.money.MoneyCheck.positive(out, Violations.at(path, \"amount\"), value.amount(), \"\");"),
            validator);
        assertTrue(validator.contains("dev.blackmarlin.money.MoneyCheck.minMoney(out, Violations.at(path, \"amount\"), value.amount(),"
            + " \"1.00\", \"\");"), validator);
        assertTrue(validator.contains("dev.blackmarlin.money.MoneyCheck.currencies(out, Violations.at(path, \"amount\"), value.amount(),"
            + " new String[] {\"NGN\", \"USD\"}, \"\");"), validator);
        assertTrue(validator.contains("// fee: @InCurrency(\"NGN\")"), validator);
        assertFalse(validator.contains("MoneyCheck.inCurrency"), "reading the JSON enforces @InCurrency");
        assertTrue(validator.contains("Check.notNull(out, Violations.at(path, \"tip\"), value.tip(), \"\");"), validator);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"constraints\":{\"x-marlin-currencies\":[\"NGN\",\"USD\"]}"), metadata);
        assertTrue(metadata.contains("\"constraints\":{\"x-marlin-currencies\":[\"NGN\"],\"x-marlin-in-currency\":\"NGN\"}"), metadata);
        assertFalse(metadata.contains("\"dev.blackmarlin.money.Money\":["), "Money is known by name, not as a record schema");
    }

    @Test
    void moneyConstraintsGoOnMoney() {
        body("@MinMoney(\"1.00\") BigDecimal amount").assertError("@MinMoney goes on a Money field, but Payment.amount is"
            + " java.math.BigDecimal. For a number use @Min.");
        body("@Currencies(\"NGN\") String currency").assertError("@Currencies goes on a Money field, but Payment.currency is"
            + " String. Remove it, or make the field dev.blackmarlin.money.Money.");
        body("@Min(1) Money amount").assertError("@Min goes on a number, but Payment.amount is dev.blackmarlin.money.Money."
            + " For an amount use @MinMoney(\"0.01\").");
    }

    @Test
    void amountsAndCodesAreChecked() {
        body("@MinMoney(\"one\") Money amount").assertError("@MinMoney(\"one\") on Payment.amount isn't an amount. Write it with"
            + " digits and a point, such as \"0.01\".");
        body("@Currencies({\"NGN\", \"usd\"}) Money amount").assertError("@Currencies({\"NGN\", \"usd\"}) on Payment.amount:"
            + " \"usd\" isn't a currency code. Write it in capitals, such as \"NGN\".");
        body("@Currencies({}) Money amount").assertError("@Currencies on Payment.amount accepts nothing. List the codes, such as"
            + " @Currencies({\"NGN\", \"USD\"}).");
    }

    @Test
    void constraintsThatCanNeverBothPassFail() {
        body("@MinMoney(\"10\") @MaxMoney(\"5\") Money amount").assertError("@MinMoney(\"10\") and @MaxMoney(\"5\") on"
            + " Payment.amount can never both pass. Make @MaxMoney at least @MinMoney.");
        body("@InCurrency(\"GHS\") @Currencies({\"NGN\", \"USD\"}) Money amount").assertError("@InCurrency(\"GHS\") and"
            + " @Currencies({\"NGN\", \"USD\"}) on Payment.amount can never both pass. Add GHS to @Currencies, or remove one of them.");
    }
}
