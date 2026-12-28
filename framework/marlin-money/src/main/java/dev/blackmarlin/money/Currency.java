package dev.blackmarlin.money;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * A currency: an ISO 4217 code such as {@code NGN}, or one the app declares, such as loyalty points
 * or a stablecoin.
 *
 * <pre>{@code
 * Currency ngn = Currency.of("NGN");
 * ngn.code();         // "NGN"
 * ngn.numericCode();  // 566
 * ngn.scale();        // 2: amounts have two decimals (kobo)
 * }</pre>
 *
 * The ISO table is compiled into the module, so a lookup reads no file. Declare other currencies
 * in config, {@code marlin.money.currencies.USDT.scale: 6}, or with {@link #declare}. In JSON a
 * currency is its code.
 *
 * <p>This isn't {@link java.util.Currency}, which can't hold declared currencies; {@link #toJdk()}
 * converts an ISO one for a library that needs it.
 */
@JsonSerialize(using = MoneyJson.CurrencyWriter.class)
@JsonDeserialize(using = MoneyJson.CurrencyReader.class)
public final class Currency implements Comparable<Currency> {

    /** The most decimals a declared currency can have. */
    public static final int MAX_SCALE = 18;

    private static final Map<String, Currency> DECLARED = new ConcurrentHashMap<>();

    private final String code;
    private final int numericCode;
    private final int scale;
    private final String name;
    private final boolean iso;

    /** An ISO currency, for {@link IsoCurrencies}. */
    Currency(String code, int numericCode, int scale, String name) {
        this(code, numericCode, scale, name, true);
    }

    private Currency(String code, int numericCode, int scale, String name, boolean iso) {
        this.code = code;
        this.numericCode = numericCode;
        this.scale = scale;
        this.name = name;
        this.iso = iso;
    }

    /**
     * The currency with this code, ISO or declared. Lower case is accepted.
     *
     * @param code such as {@code NGN}
     * @return the currency
     * @throws IllegalArgumentException when no currency has the code, naming how to declare one
     */
    public static Currency of(String code) {
        return find(code).orElseThrow(() -> new IllegalArgumentException(unknown(code)));
    }

    /**
     * The currency with this code, ISO or declared, if there is one.
     *
     * @param code such as {@code NGN}; lower case is accepted
     * @return the currency, or empty
     */
    public static Optional<Currency> find(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String upper = code.strip().toUpperCase(Locale.ROOT);
        Currency iso = isoCurrency(upper);
        return iso != null ? Optional.of(iso) : Optional.ofNullable(DECLARED.get(upper));
    }

    /**
     * Declares a currency that ISO 4217 doesn't have, such as points or a stablecoin. Config does
     * this for {@code marlin.money.currencies.<CODE>.scale} as the app starts; call it yourself in
     * a test or a tool that runs without the app. Declaring the same currency again returns it.
     *
     * @param code  2 to 12 capital letters or digits, starting with a letter, such as {@code USDT}
     * @param scale the decimals an amount has, 0 to {@value #MAX_SCALE}
     * @param name  a name for people, such as {@code Tether USD}; empty uses the code
     * @return the currency
     * @throws IllegalArgumentException when the code is an ISO one, or is declared with another
     *                                  scale
     */
    public static Currency declare(String code, int scale, String name) {
        String upper = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        if (!upper.matches("[A-Z][A-Z0-9]{1,11}")) {
            throw new IllegalArgumentException("A currency code is 2 to 12 capital letters or digits, starting with a letter, such as"
                + " USDT or POINTS; \"" + code + "\" isn't. Change the code under marlin.money.currencies.");
        }
        if (isoCurrency(upper) != null) {
            throw new IllegalArgumentException(upper + " is an ISO 4217 currency, so it can't be declared. Remove it from"
                + " marlin.money.currencies, or choose another code.");
        }
        if (scale < 0 || scale > MAX_SCALE) {
            throw new IllegalArgumentException("marlin.money.currencies." + upper + ".scale is " + scale + ", but a currency has 0 to "
                + MAX_SCALE + " decimals. Set it in that range.");
        }
        String shown = name == null || name.isBlank() ? upper : name.strip();
        Currency declared = DECLARED.computeIfAbsent(upper, c -> new Currency(c, 0, scale, shown, false));
        if (declared.scale != scale) {
            throw new IllegalArgumentException(upper + " is already declared with scale " + declared.scale + ", not " + scale
                + ". A currency keeps one scale; declare it once.");
        }
        return declared;
    }

    /**
     * Every ISO currency a country uses, then the declared ones, each sorted by code.
     *
     * @return the currencies
     */
    public static List<Currency> all() {
        List<Currency> out = new ArrayList<>(Arrays.asList(IsoCurrencies.ALL));
        DECLARED.values().stream().sorted().forEach(out::add);
        return Collections.unmodifiableList(out);
    }

    private static Currency isoCurrency(String upper) {
        Currency[] all = IsoCurrencies.ALL;
        int low = 0;
        int high = all.length - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int order = all[middle].code.compareTo(upper);
            if (order == 0) {
                return all[middle];
            }
            if (order < 0) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return null;
    }

    static String unknown(String code) {
        return "\"" + code + "\" isn't an ISO 4217 currency or one this app declares. Use a code such as NGN, USD or EUR, or"
            + " declare it in config: marlin.money.currencies." + (code == null ? "CODE" : code.strip().toUpperCase(Locale.ROOT))
            + ".scale: 2";
    }

    /** The code, such as {@code NGN}. */
    public String code() {
        return code;
    }

    /** The ISO numeric code, such as {@code 566} for NGN; {@code 0} for a declared currency. */
    public int numericCode() {
        return numericCode;
    }

    /** The decimals an amount has: {@code 2} for NGN, {@code 0} for JPY, {@code 3} for KWD. */
    public int scale() {
        return scale;
    }

    /** The English name, such as {@code Nigerian Naira}, or the declared one. */
    public String name() {
        return name;
    }

    /** Whether this is an ISO 4217 currency rather than a declared one. */
    public boolean isIso() {
        return iso;
    }

    /**
     * The JDK's currency, for a library that takes one.
     *
     * @return the {@link java.util.Currency} with this code
     * @throws IllegalStateException for a declared currency, which the JDK doesn't know
     */
    public java.util.Currency toJdk() {
        if (!iso) {
            throw new IllegalStateException(code + " is declared by this app, so java.util.Currency doesn't have it. Use"
                + " dev.blackmarlin.money.Currency for it instead.");
        }
        return java.util.Currency.getInstance(code);
    }

    @Override
    public int compareTo(Currency other) {
        return code.compareTo(other.code);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Currency c && c.code.equals(code);
    }

    @Override
    public int hashCode() {
        return code.hashCode();
    }

    /** The code, such as {@code NGN}. */
    @Override
    public String toString() {
        return code;
    }
}
