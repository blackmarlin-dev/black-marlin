package dev.blackmarlin.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;

/**
 * How many units of one currency one unit of another buys, at a time, from a source. A value, not
 * a service: fetch rates where your app gets them, and convert with
 * {@link Money#convert(ExchangeRate, RoundingMode)}.
 *
 * <pre>{@code
 * ExchangeRate rate = ExchangeRate.of(usd, ngn, "1545.20", Instant.now(), "CBN");
 * Money naira = dollars.convert(rate, RoundingMode.HALF_EVEN);
 * }</pre>
 *
 * @param from   the currency converted from
 * @param to     the currency converted to
 * @param rate   units of {@code to} per unit of {@code from}, more than zero
 * @param at     when the rate was quoted
 * @param source who quoted it, such as {@code CBN}; empty when unknown
 */
public record ExchangeRate(Currency from, Currency to, BigDecimal rate, Instant at, String source) {

    /** A rate between two currencies, more than zero. */
    public ExchangeRate {
        Objects.requireNonNull(from, "An exchange rate needs the currency it converts from");
        Objects.requireNonNull(to, "An exchange rate needs the currency it converts to");
        Objects.requireNonNull(rate, "An exchange rate needs a rate");
        Objects.requireNonNull(at, "An exchange rate needs the time it was quoted");
        source = source == null ? "" : source;
        if (from.equals(to)) {
            throw new IllegalArgumentException("A rate converts between two currencies, but both are " + from + ". An amount"
                + " in " + from + " needs no conversion.");
        }
        if (rate.signum() <= 0) {
            throw new IllegalArgumentException("The " + from + " to " + to + " rate is " + rate.toPlainString()
                + ", but a rate is more than zero. Check where it came from.");
        }
    }

    /**
     * A rate from text, such as {@code ExchangeRate.of(usd, ngn, "1545.20", Instant.now(), "CBN")}.
     *
     * @param from   the currency converted from
     * @param to     the currency converted to
     * @param rate   units of {@code to} per unit of {@code from}
     * @param at     when the rate was quoted
     * @param source who quoted it
     * @return the rate
     */
    public static ExchangeRate of(Currency from, Currency to, String rate, Instant at, String source) {
        BigDecimal value;
        try {
            value = new BigDecimal(rate.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + rate + "\" isn't a rate. Write it with digits and a point, such as"
                + " \"1545.20\".");
        }
        return new ExchangeRate(from, to, value, at, source);
    }

    /**
     * The rate the other way, from {@code to} to {@code from}.
     *
     * @param decimals how many decimals the inverse keeps
     * @param rounding how to round the ones it doesn't
     * @return the inverse rate, with the same time and source
     */
    public ExchangeRate inverse(int decimals, RoundingMode rounding) {
        return new ExchangeRate(to, from, BigDecimal.ONE.divide(rate, decimals, rounding), at, source);
    }
}
