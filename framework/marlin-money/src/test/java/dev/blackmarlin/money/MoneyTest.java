package dev.blackmarlin.money;

import static java.math.RoundingMode.HALF_EVEN;
import static java.math.RoundingMode.HALF_UP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Money and Currency need no app: the arithmetic, splits, rates and formatting. */
class MoneyTest {

    private final Currency ngn = Currency.of("NGN");
    private final Currency usd = Currency.of("USD");

    @Test
    void currenciesComeFromTheIsoTable() {
        assertEquals(566, ngn.numericCode());
        assertEquals(2, ngn.scale());
        assertEquals("Nigerian Naira", ngn.name());
        assertEquals(0, Currency.of("JPY").scale());
        assertEquals(3, Currency.of("KWD").scale());
        assertEquals(ngn, Currency.of("ngn"), "lower case is accepted");
        assertEquals(java.util.Currency.getInstance("NGN"), ngn.toJdk());
        assertTrue(Currency.all().size() > 150);
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> Currency.of("XYZ"));
        assertEquals("\"XYZ\" isn't an ISO 4217 currency or one this app declares. Use a code such as NGN, USD or EUR, or"
            + " declare it in config: marlin.money.currencies.XYZ.scale: 2", unknown.getMessage());
    }

    @Test
    void anAppDeclaresTheCurrenciesIsoDoesntHave() {
        Currency usdt = Currency.declare("USDT", 6, "Tether USD");
        assertEquals(usdt, Currency.of("USDT"));
        assertEquals(6, usdt.scale());
        assertFalse(usdt.isIso());
        assertEquals(usdt, Currency.declare("usdt", 6, ""), "declaring it again returns it");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Currency.declare("USDT", 2, ""))
            .getMessage().startsWith("USDT is already declared with scale 6, not 2."));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Currency.declare("NGN", 2, ""))
            .getMessage().startsWith("NGN is an ISO 4217 currency, so it can't be declared."));
        assertTrue(assertThrows(IllegalStateException.class, usdt::toJdk).getMessage().contains("java.util.Currency doesn't"));
        assertEquals("USDT 1,250.500000", Money.of("1250.5", usdt).format(Locale.US));
    }

    @Test
    void anAmountIsAlwaysAtItsCurrencysScale() {
        assertEquals(new BigDecimal("1250.00"), Money.of("1250", ngn).amount());
        assertEquals(Money.of("5", ngn), Money.of("5.00", ngn));
        assertEquals(Money.of("5", ngn).hashCode(), Money.of("5.00", ngn).hashCode());
        assertNotEquals(Money.of("5", ngn), Money.of("5", usd));
        assertEquals("NGN 1250.00", Money.of("1250", "NGN").toString());
        IllegalArgumentException tooMany = assertThrows(IllegalArgumentException.class, () -> Money.of("12.345", ngn));
        assertEquals("NGN 12.345 has more decimals than NGN's 2. Pass a rounding mode, Money.of(amount, currency,"
            + " RoundingMode.HALF_EVEN), or use a currency with more decimals.", tooMany.getMessage());
        assertEquals(Money.of("12.34", ngn), Money.of(new BigDecimal("12.345"), ngn, HALF_EVEN));
        assertEquals(Money.of("12.35", ngn), Money.of(new BigDecimal("12.345"), ngn, HALF_UP));
    }

    @Test
    void minorUnitsAreWhatPaymentProvidersSend() {
        assertEquals(Money.of("1250.00", ngn), Money.ofMinor(125_000, ngn));
        assertEquals(125_000, Money.of("1250", ngn).minorUnits());
        assertEquals(500, Money.of("500", "JPY").minorUnits());
        assertEquals(Money.of("1.250", "KWD"), Money.ofMinor(1250, Currency.of("KWD")));
    }

    @Test
    void arithmeticStaysInOneCurrency() {
        Money price = Money.of("1250.00", ngn);
        assertEquals(Money.of("4250.00", ngn), price.times(3).plus(Money.of("500", ngn)));
        assertEquals(Money.of("-250.00", ngn), price.minus(Money.of("1500", ngn)));
        assertEquals(Money.of("250", ngn), Money.of("-250", ngn).abs());
        assertTrue(price.isGreaterThan(Money.of("1000", ngn)));
        assertEquals(Money.of("1000", ngn), price.min(Money.of("1000", ngn)));
        assertEquals(Money.of("12.50", ngn), Money.sum(ngn, List.of(Money.of("10", ngn), Money.of("2.50", ngn))));
        CurrencyMismatch mismatch = assertThrows(CurrencyMismatch.class, () -> price.plus(Money.of("5", usd)));
        assertEquals("Can't add USD 5.00 to NGN 1250.00: they're different currencies. Convert one first with an"
            + " ExchangeRate: amount.convert(rate, RoundingMode.HALF_EVEN).", mismatch.getMessage());
        assertThrows(CurrencyMismatch.class, () -> price.isLessThan(Money.of("5", usd)));
    }

    @Test
    void anythingThatMakesMoreDecimalsTakesARoundingMode() {
        Money price = Money.of("10.00", ngn);
        assertEquals(Money.of("3.33", ngn), price.dividedBy(3, HALF_EVEN));
        assertEquals(Money.of("15.42", ngn), price.times(new BigDecimal("1.5425"), HALF_EVEN), "15.425 to the even digit");
        assertEquals(Money.of("0.15", ngn), price.percent("1.5", HALF_EVEN));
        assertEquals(Money.of("0.03", ngn), price.bps(25, HALF_UP));
        assertThrows(ArithmeticException.class, () -> price.dividedBy(0, HALF_EVEN));
    }

    @Test
    void splitsNeverLoseAMinorUnit() {
        assertEquals(List.of(Money.of("33.34", ngn), Money.of("33.33", ngn), Money.of("33.33", ngn)), Money.of("100", ngn).split(3));
        assertEquals(List.of(Money.of("-33.34", ngn), Money.of("-33.33", ngn), Money.of("-33.33", ngn)),
            Money.of("-100", ngn).split(3));
        assertEquals(List.of(Money.of("70", ngn), Money.of("30", ngn)), Money.of("100", ngn).allocate(70, 30));
        assertEquals(List.of(Money.of("0.03", ngn), Money.of("0.01", ngn), Money.of("0.01", ngn)),
            Money.of("0.05", ngn).allocate(2, 1, 1), "the remainder goes to the largest ratio");
        assertEquals(List.of(Money.of("0", ngn), Money.of("0.05", ngn)), Money.of("0.05", ngn).allocate(0, 1));
        List<Money> parts = Money.of("1000.01", ngn).allocate(List.of(new BigDecimal("0.3333"), new BigDecimal("0.6667")));
        assertEquals(Money.of("1000.01", ngn), Money.sum(ngn, parts));
        assertThrows(IllegalArgumentException.class, () -> Money.of("1", ngn).split(0));
        assertThrows(IllegalArgumentException.class, () -> Money.of("1", ngn).allocate(0, 0));
    }

    @Test
    void exchangeRatesAreValues() {
        ExchangeRate rate = ExchangeRate.of(usd, ngn, "1545.20", Instant.parse("2026-12-28T09:00:00Z"), "CBN");
        assertEquals(Money.of("15452.00", ngn), Money.of("10", usd).convert(rate, HALF_EVEN));
        CurrencyMismatch wrong = assertThrows(CurrencyMismatch.class, () -> Money.of("10", "GHS").convert(rate, HALF_EVEN));
        assertEquals("This rate converts USD to NGN, but the amount is GHS 10.00. Use a rate from GHS.", wrong.getMessage());
        assertEquals(Money.of("10.00", usd), Money.of("15452", ngn).convert(rate.inverse(10, HALF_EVEN), HALF_EVEN));
        assertThrows(IllegalArgumentException.class, () -> ExchangeRate.of(usd, usd, "1", Instant.now(), ""));
        assertThrows(IllegalArgumentException.class, () -> ExchangeRate.of(usd, ngn, "0", Instant.now(), ""));
    }

    @Test
    void formattingFollowsTheLocale() {
        Locale nigeria = Locale.of("en", "NG");
        assertEquals("₦1,250.00", Money.of("1250", ngn).format(nigeria));
        assertEquals(Money.of("1250", ngn), Money.parse("₦1,250.00", nigeria));
        assertEquals(Money.of("1250", ngn), Money.parse("NGN 1250.00", nigeria), "toString() reads back too");
        assertEquals(Money.of("12.5", usd), Money.parse(Money.of("12.5", usd).format(nigeria), usd, nigeria));
        assertEquals("$12.50", Money.of("12.5", usd).format(Locale.US));
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> Money.parse("twelve", nigeria));
        assertEquals("\"twelve\" isn't NGN in en-NG. Write it like ₦1,250.00 or NGN 1250.00.", bad.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Money.parse("₦1", Locale.ENGLISH));
    }
}
