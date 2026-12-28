package dev.blackmarlin.money;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * How generated repositories store {@link Money} and {@link Currency} (ADR 0083, phase 3). An
 * {@code @InCurrency("NGN") Money total} component is one {@code numeric} column holding the
 * amount; a {@code Currency} component is a text column holding the code. You don't call these:
 * the repositories marlin-data and marlin-mongo generate do, so their code stays readable.
 */
public final class MoneyColumns {

    private MoneyColumns() {
    }

    /** The amount read from a column, in the component's currency; null stays null. */
    public static Money money(BigDecimal amount, String currency) {
        return amount == null ? null : new Money(amount, Currency.of(currency));
    }

    /**
     * The amount to store for a component in {@code currency}; null stays null.
     *
     * @throws CurrencyMismatch when {@code money} is in another currency
     */
    public static BigDecimal amount(Money money, String currency) {
        if (money == null) {
            return null;
        }
        if (!money.currency().code().equals(currency)) {
            throw new CurrencyMismatch("This column holds " + currency + " amounts, and " + money + " is in "
                + money.currency().code() + ". Convert it with an ExchangeRate first, or store it in a column of its own"
                + " currency.");
        }
        return money.amount();
    }

    /** The amounts to send in an array, for {@code = any(?)}; each must be in {@code currency}. */
    public static List<BigDecimal> amounts(Collection<Money> values, String currency) {
        List<BigDecimal> out = new ArrayList<>(values.size());
        for (Money m : values) {
            out.add(amount(m, currency));
        }
        return out;
    }

    /** Reads back the text a keyset cursor holds for an amount in {@code currency}. */
    public static Money parse(String text, String currency) {
        return Money.parse(text, Currency.of(currency), Locale.ROOT);
    }

    /** The currency read from a column; null stays null. */
    public static Currency currency(String code) {
        return code == null ? null : Currency.of(code);
    }

    /** The code to store for a currency; null stays null. */
    public static String code(Currency currency) {
        return currency == null ? null : currency.code();
    }

    /** The codes to send in an array, for {@code = any(?)}. */
    public static List<String> codes(Collection<Currency> values) {
        List<String> out = new ArrayList<>(values.size());
        for (Currency c : values) {
            out.add(code(c));
        }
        return out;
    }
}
