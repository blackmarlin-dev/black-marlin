package dev.blackmarlin.money;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.text.ParsePosition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * An amount of one currency, always at the currency's scale: {@code NGN 1250.00}, {@code JPY 500},
 * {@code KWD 1.250}. Immutable.
 *
 * <pre>{@code
 * Currency ngn = Currency.of("NGN");
 * Money price = Money.of("1250.00", ngn);           // or Money.of("1250", "NGN")
 * Money fromProvider = Money.ofMinor(125_000, ngn);  // kobo, as payment providers send it
 * long kobo = price.minorUnits();                    // 125000
 * Money total = price.times(3).plus(Money.of("500", ngn));
 * List<Money> shares = total.split(3);              // never loses a kobo
 * }</pre>
 *
 * <ul>
 *   <li><b>One currency at a time.</b> Adding, subtracting and comparing take Money of the same
 *       currency, or throw {@link CurrencyMismatch}. Convert with an {@link ExchangeRate}
 *       first.</li>
 *   <li><b>No silent rounding.</b> An operation that can make more decimals than the currency has
 *       takes a {@link RoundingMode}, and an amount with too many decimals throws.</li>
 *   <li><b>In JSON</b> it's {@code {"amount": "1250.00", "currency": "NGN"}}, the amount a string
 *       so no client turns it into a double; {@code marlin.money.json: minor-units} sends
 *       {@code {"amount": 125000, "currency": "NGN"}} instead.</li>
 * </ul>
 *
 * Two amounts are equal when their currencies and amounts are: {@code NGN 5} equals
 * {@code NGN 5.00}.
 *
 * @param amount   the amount, at the currency's scale
 * @param currency the currency
 */
@JsonSerialize(using = MoneyJson.Writer.class)
@JsonDeserialize(using = MoneyJson.Reader.class)
public record Money(BigDecimal amount, Currency currency) implements Comparable<Money> {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    /**
     * An amount at the currency's scale.
     *
     * @throws IllegalArgumentException when the amount has more decimals than the currency
     */
    public Money {
        Objects.requireNonNull(currency, "Money needs a currency, such as Currency.of(\"NGN\")");
        Objects.requireNonNull(amount, "Money needs an amount; use Money.zero(currency) for none");
        if (amount.stripTrailingZeros().scale() > currency.scale()) {
            throw new IllegalArgumentException(currency.code() + " " + amount.toPlainString() + " has more decimals than "
                + currency.code() + "'s " + currency.scale() + ". Pass a rounding mode, Money.of(amount, currency,"
                + " RoundingMode.HALF_EVEN), or use a currency with more decimals.");
        }
        amount = amount.setScale(currency.scale(), RoundingMode.UNNECESSARY);
    }

    // ------------------------------------------------------------------ creating

    /**
     * Money from a decimal amount, such as {@code Money.of("1250.00", ngn)}.
     *
     * @param amount   the amount, with at most the currency's decimals
     * @param currency the currency
     * @return the money
     * @throws IllegalArgumentException when the amount isn't a number or has too many decimals
     */
    public static Money of(String amount, Currency currency) {
        return new Money(decimal(amount), currency);
    }

    /**
     * Money from a decimal amount and a currency code, such as {@code Money.of("1250", "NGN")}.
     *
     * @param amount the amount, with at most the currency's decimals
     * @param code   the currency's code
     * @return the money
     */
    public static Money of(String amount, String code) {
        return of(amount, Currency.of(code));
    }

    /**
     * Money from a decimal amount.
     *
     * @param amount   the amount, with at most the currency's decimals
     * @param currency the currency
     * @return the money
     */
    public static Money of(BigDecimal amount, Currency currency) {
        return new Money(amount, currency);
    }

    /**
     * Money from an amount with any number of decimals, rounded to the currency's scale.
     *
     * @param amount   the amount
     * @param currency the currency
     * @param rounding how to round the decimals the currency doesn't have
     * @return the money
     */
    public static Money of(BigDecimal amount, Currency currency, RoundingMode rounding) {
        return new Money(amount.setScale(currency.scale(), rounding), currency);
    }

    /**
     * Money from minor units, as payment providers send it: {@code Money.ofMinor(125_000, ngn)} is
     * {@code NGN 1250.00}.
     *
     * @param minorUnits the amount in the currency's smallest unit, such as kobo or cents
     * @param currency   the currency
     * @return the money
     */
    public static Money ofMinor(long minorUnits, Currency currency) {
        return new Money(BigDecimal.valueOf(minorUnits, currency.scale()), currency);
    }

    /**
     * No money of a currency.
     *
     * @param currency the currency
     * @return {@code 0} at the currency's scale
     */
    public static Money zero(Currency currency) {
        return new Money(BigDecimal.ZERO, currency);
    }

    /**
     * The total of some amounts of one currency; {@link #zero} when there are none.
     *
     * @param currency the currency every amount has
     * @param amounts  the amounts
     * @return their sum
     * @throws CurrencyMismatch when an amount has another currency
     */
    public static Money sum(Currency currency, Iterable<Money> amounts) {
        Money total = zero(currency);
        for (Money amount : amounts) {
            total = total.plus(amount);
        }
        return total;
    }

    /**
     * Reads money as {@link #format} writes it in the locale's own currency, such as
     * {@code ₦1,250.00} in {@code en-NG}, or as {@link #toString()} writes it,
     * {@code NGN 1250.00}.
     *
     * @param text   the text
     * @param locale a locale with a country, whose currency the text is in
     * @return the money
     * @throws IllegalArgumentException when the text isn't money in that locale
     */
    public static Money parse(String text, Locale locale) {
        Money written = fromToString(text);
        if (written != null) {
            return written;
        }
        java.util.Currency local;
        try {
            local = java.util.Currency.getInstance(locale);
        } catch (IllegalArgumentException noCountry) {
            local = null;
        }
        if (local == null) {
            throw new IllegalArgumentException("The locale " + locale.toLanguageTag() + " has no country, so it has no currency."
                + " Name the currency: Money.parse(text, currency, locale).");
        }
        return parse(text, Currency.of(local.getCurrencyCode()), locale);
    }

    /**
     * Reads money in a currency as {@link #format} writes it in a locale, such as
     * {@code US$1,250.00} in {@code en-NG}, or as {@link #toString()} writes it.
     *
     * @param text     the text
     * @param currency the currency the text is in
     * @param locale   the locale it was written in
     * @return the money
     * @throws IllegalArgumentException when the text isn't money in that currency and locale
     */
    public static Money parse(String text, Currency currency, Locale locale) {
        Money written = fromToString(text);
        if (written != null) {
            if (!written.currency.equals(currency)) {
                throw new CurrencyMismatch("\"" + text + "\" is " + written.currency + ", not " + currency
                    + ". Parse it with " + written.currency + ", or convert it with an ExchangeRate.");
            }
            return written;
        }
        DecimalFormat format = format(currency, locale);
        format.setParseBigDecimal(true);
        String trimmed = text == null ? "" : text.strip();
        ParsePosition position = new ParsePosition(0);
        Number number = format.parse(trimmed, position);
        if (number == null || position.getIndex() != trimmed.length()) {
            throw new IllegalArgumentException("\"" + text + "\" isn't " + currency + " in " + locale.toLanguageTag()
                + ". Write it like " + ofMinor(125_000, currency).format(locale) + " or "
                + ofMinor(125_000, currency) + ".");
        }
        return new Money((BigDecimal) number, currency);
    }

    private static Money fromToString(String text) {
        if (text == null) {
            return null;
        }
        String[] parts = text.strip().split("\\s+");
        if (parts.length != 2 || !parts[0].matches("[A-Za-z][A-Za-z0-9]{1,11}") || !parts[1].matches("-?\\d+(\\.\\d+)?")) {
            return null;
        }
        return Currency.find(parts[0]).map(c -> of(parts[1], c)).orElse(null);
    }

    private static BigDecimal decimal(String amount) {
        try {
            return new BigDecimal(amount.strip());
        } catch (NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException("\"" + amount + "\" isn't an amount. Write it with digits and a point, such as"
                + " \"1250.00\".");
        }
    }

    // ------------------------------------------------------------------ reading

    /**
     * The amount in the currency's smallest unit, such as kobo or cents, for a payment provider.
     *
     * @return {@code 125000} for {@code NGN 1250.00}
     * @throws ArithmeticException when it doesn't fit in a long
     */
    public long minorUnits() {
        try {
            return amount.unscaledValue().longValueExact();
        } catch (ArithmeticException e) {
            throw new ArithmeticException(this + " is too large to count in minor units as a long. Use amount() instead.");
        }
    }

    /** {@code -1}, {@code 0} or {@code 1}, as the amount is negative, zero or positive. */
    public int signum() {
        return amount.signum();
    }

    /** Whether the amount is zero. */
    public boolean isZero() {
        return amount.signum() == 0;
    }

    /** Whether the amount is more than zero. */
    public boolean isPositive() {
        return amount.signum() > 0;
    }

    /** Whether the amount is less than zero. */
    public boolean isNegative() {
        return amount.signum() < 0;
    }

    // ------------------------------------------------------------------ arithmetic in one currency

    /**
     * This plus another amount of the same currency.
     *
     * @param other the amount to add
     * @return the sum
     * @throws CurrencyMismatch when the currencies differ
     */
    public Money plus(Money other) {
        same(other, "add");
        return new Money(amount.add(other.amount), currency);
    }

    /**
     * This minus another amount of the same currency.
     *
     * @param other the amount to subtract
     * @return the difference, negative when {@code other} is larger
     * @throws CurrencyMismatch when the currencies differ
     */
    public Money minus(Money other) {
        same(other, "subtract");
        return new Money(amount.subtract(other.amount), currency);
    }

    /** The amount with its sign reversed. */
    public Money negate() {
        return new Money(amount.negate(), currency);
    }

    /** The amount without its sign. */
    public Money abs() {
        return amount.signum() < 0 ? negate() : this;
    }

    /**
     * This times a whole number, which needs no rounding.
     *
     * @param quantity such as a number of items
     * @return the product
     */
    public Money times(long quantity) {
        return new Money(amount.multiply(BigDecimal.valueOf(quantity)), currency);
    }

    /**
     * This times a decimal, rounded to the currency's scale.
     *
     * @param factor   such as an exchange of units or a rate
     * @param rounding how to round the decimals the currency doesn't have
     * @return the product
     */
    public Money times(BigDecimal factor, RoundingMode rounding) {
        return new Money(amount.multiply(factor).setScale(currency.scale(), rounding), currency);
    }

    /**
     * This divided by a whole number, rounded to the currency's scale. To share an amount without
     * losing a minor unit, use {@link #split} instead.
     *
     * @param divisor  not zero
     * @param rounding how to round the decimals the currency doesn't have
     * @return the quotient
     */
    public Money dividedBy(long divisor, RoundingMode rounding) {
        return dividedBy(BigDecimal.valueOf(divisor), rounding);
    }

    /**
     * This divided by a decimal, rounded to the currency's scale.
     *
     * @param divisor  not zero
     * @param rounding how to round the decimals the currency doesn't have
     * @return the quotient
     */
    public Money dividedBy(BigDecimal divisor, RoundingMode rounding) {
        if (divisor.signum() == 0) {
            throw new ArithmeticException("Can't divide " + this + " by zero. Check the divisor first.");
        }
        return new Money(amount.divide(divisor, currency.scale(), rounding), currency);
    }

    /**
     * A percentage of this: {@code fee.percent("1.5", HALF_EVEN)} is 1.5%.
     *
     * @param percent  such as {@code "1.5"}
     * @param rounding how to round the decimals the currency doesn't have
     * @return the share
     */
    public Money percent(String percent, RoundingMode rounding) {
        return percent(decimal(percent), rounding);
    }

    /**
     * A percentage of this.
     *
     * @param percent  such as {@code 1.5}
     * @param rounding how to round the decimals the currency doesn't have
     * @return the share
     */
    public Money percent(BigDecimal percent, RoundingMode rounding) {
        return new Money(amount.multiply(percent).divide(HUNDRED, currency.scale(), rounding), currency);
    }

    /**
     * Basis points of this: {@code amount.bps(25, HALF_UP)} is 0.25%.
     *
     * @param basisPoints hundredths of a percent
     * @param rounding    how to round the decimals the currency doesn't have
     * @return the share
     */
    public Money bps(long basisPoints, RoundingMode rounding) {
        return new Money(amount.multiply(BigDecimal.valueOf(basisPoints)).divide(TEN_THOUSAND, currency.scale(), rounding), currency);
    }

    /**
     * Splits this into equal parts that sum to it exactly: they differ by at most one minor unit,
     * the larger ones first. {@code NGN 100.00} in three is {@code 33.34, 33.33, 33.33}.
     *
     * @param parts how many, at least 1
     * @return the parts
     */
    public List<Money> split(int parts) {
        if (parts < 1) {
            throw new IllegalArgumentException("Split " + this + " into at least 1 part, not " + parts + ".");
        }
        int[] ratios = new int[parts];
        Arrays.fill(ratios, 1);
        return allocate(ratios);
    }

    /**
     * Splits this by ratios, the parts summing to it exactly: {@code allocate(70, 30)}. A remainder
     * of minor units goes one each to the largest ratios first.
     *
     * @param ratios zero or more each, at least one more than zero
     * @return one part per ratio, in order
     */
    public List<Money> allocate(int... ratios) {
        List<BigDecimal> decimals = new ArrayList<>(ratios.length);
        for (int ratio : ratios) {
            decimals.add(BigDecimal.valueOf(ratio));
        }
        return allocate(decimals);
    }

    /**
     * Splits this by decimal ratios, the parts summing to it exactly. A remainder of minor units
     * goes one each to the largest ratios first.
     *
     * @param ratios zero or more each, at least one more than zero
     * @return one part per ratio, in order
     */
    public List<Money> allocate(List<BigDecimal> ratios) {
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal ratio : ratios) {
            if (ratio.signum() < 0) {
                throw new IllegalArgumentException("Ratios can't be negative, but " + ratios + " has " + ratio.toPlainString()
                    + ". Use zero or more.");
            }
            total = total.add(ratio);
        }
        if (total.signum() == 0) {
            throw new IllegalArgumentException("Allocate " + this + " by at least one ratio more than zero; got " + ratios + ".");
        }
        BigInteger units = amount.unscaledValue();
        BigInteger[] shares = new BigInteger[ratios.size()];
        BigInteger given = BigInteger.ZERO;
        for (int i = 0; i < shares.length; i++) {
            shares[i] = new BigDecimal(units).multiply(ratios.get(i)).divide(total, 0, RoundingMode.DOWN).toBigIntegerExact();
            given = given.add(shares[i]);
        }
        BigInteger left = units.subtract(given);
        BigInteger step = BigInteger.valueOf(left.signum());
        List<Integer> largestFirst = new ArrayList<>();
        for (int i = 0; i < shares.length; i++) {
            if (ratios.get(i).signum() > 0) {
                largestFirst.add(i);
            }
        }
        largestFirst.sort(Comparator.comparing((Integer i) -> ratios.get(i)).reversed());
        for (int n = 0; left.signum() != 0; n = (n + 1) % largestFirst.size()) {
            int i = largestFirst.get(n);
            shares[i] = shares[i].add(step);
            left = left.subtract(step);
        }
        List<Money> out = new ArrayList<>(shares.length);
        for (BigInteger share : shares) {
            out.add(new Money(new BigDecimal(share, currency.scale()), currency));
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * This in another currency.
     *
     * @param rate     a rate from this currency
     * @param rounding how to round the decimals the other currency doesn't have
     * @return the converted amount, in {@code rate.to()}
     * @throws CurrencyMismatch when the rate is from another currency
     */
    public Money convert(ExchangeRate rate, RoundingMode rounding) {
        if (!rate.from().equals(currency)) {
            throw new CurrencyMismatch("This rate converts " + rate.from() + " to " + rate.to() + ", but the amount is " + this
                + ". Use a rate from " + currency + ".");
        }
        return new Money(amount.multiply(rate.rate()).setScale(rate.to().scale(), rounding), rate.to());
    }

    // ------------------------------------------------------------------ comparing

    /**
     * Compares amounts of the same currency.
     *
     * @throws CurrencyMismatch when the currencies differ
     */
    @Override
    public int compareTo(Money other) {
        same(other, "compare");
        return amount.compareTo(other.amount);
    }

    /** Whether this is more than an amount of the same currency. */
    public boolean isGreaterThan(Money other) {
        return compareTo(other) > 0;
    }

    /** Whether this is at least an amount of the same currency. */
    public boolean isGreaterThanOrEqualTo(Money other) {
        return compareTo(other) >= 0;
    }

    /** Whether this is less than an amount of the same currency. */
    public boolean isLessThan(Money other) {
        return compareTo(other) < 0;
    }

    /** Whether this is at most an amount of the same currency. */
    public boolean isLessThanOrEqualTo(Money other) {
        return compareTo(other) <= 0;
    }

    /** The smaller of this and an amount of the same currency. */
    public Money min(Money other) {
        return compareTo(other) <= 0 ? this : other;
    }

    /** The larger of this and an amount of the same currency. */
    public Money max(Money other) {
        return compareTo(other) >= 0 ? this : other;
    }

    private void same(Money other, String verb) {
        Objects.requireNonNull(other, "Can't " + verb + " null money");
        if (!other.currency.equals(currency)) {
            String phrase = switch (verb) {
                case "add" -> "add " + other + " to " + this;
                case "subtract" -> "subtract " + other + " from " + this;
                default -> verb + " " + this + " with " + other;
            };
            throw new CurrencyMismatch("Can't " + phrase + ": they're different currencies. Convert one first with an"
                + " ExchangeRate: amount.convert(rate, RoundingMode.HALF_EVEN).");
        }
    }

    // ------------------------------------------------------------------ writing

    /**
     * The amount as people read it in a locale: {@code ₦1,250.00} in {@code en-NG},
     * {@code NGN 1,250.00} where the locale has no symbol for it. A declared currency shows its
     * code.
     *
     * @param locale such as {@code Locale.of("en", "NG")}
     * @return the text
     */
    public String format(Locale locale) {
        return format(currency, locale).format(amount);
    }

    private static DecimalFormat format(Currency currency, Locale locale) {
        DecimalFormat format;
        if (currency.isIso() && NumberFormat.getCurrencyInstance(locale) instanceof DecimalFormat local) {
            format = local;
            format.setCurrency(currency.toJdk());
        } else {
            format = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(locale));
            format.setPositivePrefix(currency.code() + " ");
            format.setNegativePrefix("-" + currency.code() + " ");
        }
        format.setMinimumFractionDigits(currency.scale());
        format.setMaximumFractionDigits(currency.scale());
        format.setRoundingMode(RoundingMode.UNNECESSARY);
        return format;
    }

    /** The code and the plain amount, such as {@code NGN 1250.00}, for logs. */
    @Override
    public String toString() {
        return currency.code() + " " + amount.toPlainString();
    }
}
