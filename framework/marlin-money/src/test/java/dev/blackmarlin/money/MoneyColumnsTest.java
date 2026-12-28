package dev.blackmarlin.money;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class MoneyColumnsTest {

    @Test
    void amountsGoInAndComeBackInTheColumnsCurrency() {
        Money total = Money.of("1250.50", "NGN");
        assertEquals(new BigDecimal("1250.50"), MoneyColumns.amount(total, "NGN"));
        assertEquals(total, MoneyColumns.money(new BigDecimal("1250.5000"), "NGN"));
        assertNull(MoneyColumns.money(null, "NGN"));
        assertNull(MoneyColumns.amount(null, "NGN"));
        assertEquals(total, MoneyColumns.parse(total.toString(), "NGN"));
    }

    @Test
    void anotherCurrencyIsRefused() {
        CurrencyMismatch e = assertThrows(CurrencyMismatch.class,
            () -> MoneyColumns.amounts(List.of(Money.of("10.00", "USD")), "NGN"));
        assertTrue(e.getMessage().contains("This column holds NGN amounts, and USD 10.00 is in USD."), e.getMessage());
    }

    @Test
    void currenciesAreTheirCodes() {
        assertEquals("GHS", MoneyColumns.code(Currency.of("GHS")));
        assertEquals(Currency.of("GHS"), MoneyColumns.currency("GHS"));
        assertEquals(List.of("NGN", "USD"), MoneyColumns.codes(List.of(Currency.of("NGN"), Currency.of("USD"))));
        assertNull(MoneyColumns.currency(null));
    }
}
