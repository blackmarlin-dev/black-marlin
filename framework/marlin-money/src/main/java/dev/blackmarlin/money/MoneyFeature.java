package dev.blackmarlin.money;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Feature;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reads {@code marlin.money} as the app starts: the JSON mode, and the currencies the app declares.
 *
 * <pre>{@code
 * marlin:
 *   money:
 *     json: decimal-string     # or minor-units
 *     currencies:
 *       USDT: { scale: 6, name: Tether USD }
 *       POINTS: { scale: 0 }
 * }</pre>
 */
public final class MoneyFeature implements Feature {

    private static final String CURRENCIES = "marlin.money.currencies.";

    @Override
    public String name() {
        return "money";
    }

    @Override
    public void install(MarlinApp app) {
        configure(app.config());
    }

    /** Applies the settings; separate from {@link #install} so tests can call it with a Config. */
    static void configure(Config config) {
        String json = config.getString("marlin.money.json", "decimal-string").strip().toLowerCase(Locale.ROOT);
        MoneyJson.mode(switch (json) {
            case "decimal-string" -> MoneyJson.Mode.DECIMAL_STRING;
            case "minor-units" -> MoneyJson.Mode.MINOR_UNITS;
            default -> throw new IllegalStateException("marlin.money.json is \"" + json + "\", but it's decimal-string"
                + " ({\"amount\": \"1250.00\"}) or minor-units ({\"amount\": 125000}). Set one of them.");
        });
        Set<String> codes = new TreeSet<>();
        for (String key : config.keys()) {
            if (key.startsWith(CURRENCIES)) {
                String rest = key.substring(CURRENCIES.length());
                int dot = rest.indexOf('.');
                String field = dot < 0 ? "" : rest.substring(dot + 1);
                if (dot < 0 || !(field.equals("scale") || field.equals("name"))) {
                    throw new IllegalStateException(key + " isn't a currency setting. Declare a currency with "
                        + CURRENCIES + "<CODE>.scale and, if you like, .name.");
                }
                codes.add(rest.substring(0, dot));
            }
        }
        for (String code : codes) {
            String scale = config.get(CURRENCIES + code + ".scale").orElseThrow(() -> new IllegalStateException(
                CURRENCIES + code + " has no scale. Set " + CURRENCIES + code + ".scale to the decimals an amount has,"
                    + " such as 2."));
            int decimals;
            try {
                decimals = Integer.parseInt(scale.strip());
            } catch (NumberFormatException e) {
                throw new IllegalStateException(CURRENCIES + code + ".scale is \"" + scale + "\", but it's a whole number of"
                    + " decimals, such as 2.");
            }
            Currency.declare(code, decimals, config.getString(CURRENCIES + code + ".name", ""));
        }
    }
}
