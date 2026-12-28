package dev.blackmarlin.money;

import dev.blackmarlin.core.validation.Violations;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The checks behind {@code @Positive}, {@code @PositiveOrZero}, {@link MinMoney @MinMoney},
 * {@link MaxMoney @MaxMoney} and {@link Currencies @Currencies} on a {@link Money} field, called by
 * generated validators. {@code null} passes; {@code message} empty means the default wording.
 */
public final class MoneyCheck {

    private MoneyCheck() {
    }

    /** {@code @Positive} */
    public static void positive(Violations out, String field, Object value, String message) {
        Money money = money(value);
        if (money != null && !money.isPositive()) {
            out.add(field, or(message, "must be greater than 0"));
        }
    }

    /** {@code @PositiveOrZero} */
    public static void positiveOrZero(Violations out, String field, Object value, String message) {
        Money money = money(value);
        if (money != null && money.isNegative()) {
            out.add(field, or(message, "must be 0 or more"));
        }
    }

    /** {@code @MinMoney}: at least {@code min}, in the value's own currency. */
    public static void minMoney(Violations out, String field, Object value, String min, String message) {
        Money money = money(value);
        if (money != null && money.amount().compareTo(new BigDecimal(min)) < 0) {
            out.add(field, or(message, "must be at least " + money.currency() + " " + min));
        }
    }

    /** {@code @MaxMoney}: at most {@code max}, in the value's own currency. */
    public static void maxMoney(Violations out, String field, Object value, String max, String message) {
        Money money = money(value);
        if (money != null && money.amount().compareTo(new BigDecimal(max)) > 0) {
            out.add(field, or(message, "must be at most " + money.currency() + " " + max));
        }
    }

    /** {@code @Currencies}: one of {@code codes}. */
    public static void currencies(Violations out, String field, Object value, String[] codes, String message) {
        Money money = money(value);
        if (money != null && !Arrays.asList(codes).contains(money.currency().code())) {
            out.add(field, or(message, "must be in " + list(Arrays.asList(codes)) + "; got " + money.currency()));
        }
    }

    private static String list(List<String> codes) {
        if (codes.size() == 1) {
            return codes.getFirst();
        }
        return String.join(", ", codes.subList(0, codes.size() - 1)) + " or " + codes.getLast();
    }

    private static Money money(Object value) {
        Object v = value instanceof Optional<?> o ? o.orElse(null) : value;
        return (Money) v;
    }

    private static String or(String message, String fallback) {
        return message == null || message.isEmpty() ? fallback : message;
    }
}
