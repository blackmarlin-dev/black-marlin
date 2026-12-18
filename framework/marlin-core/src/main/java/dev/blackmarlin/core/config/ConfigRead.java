package dev.blackmarlin.core.config;

import dev.blackmarlin.core.validation.Violation;
import dev.blackmarlin.core.validation.Violations;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads one {@code @Config} record's keys for its generated reader. Each method records what's
 * wrong instead of throwing, so {@link #finish} reports every missing, invalid and unknown key at
 * once.
 */
public final class ConfigRead {

    private final Config config;
    private final String record;
    private final String prefix;
    private final List<ConfigKey> keys;
    private final List<String> problems = new ArrayList<>();
    // Keys already reported as missing or invalid; their constraint violations would repeat it.
    private final Set<String> reported = new java.util.HashSet<>();

    /**
     * Starts reading a record.
     *
     * @param config the app's config
     * @param record the record's simple name, for messages
     * @param prefix its {@code @Config} prefix
     * @param keys   every key it reads
     */
    public ConfigRead(Config config, String record, String prefix, List<ConfigKey> keys) {
        this.config = config;
        this.record = record;
        this.prefix = prefix;
        this.keys = keys;
        keys.stream().filter(ConfigKey::secret).forEach(k -> Config.markSecret(k.key()));
    }

    /**
     * A key that must be set.
     *
     * @param key  the full key
     * @param type its converter
     * @param <T>  the value type
     * @return the value, or null after recording that it's missing or invalid
     */
    public <T> T required(String key, ConfigType<T> type) {
        Optional<String> text = config.lookup(key);
        if (text.isEmpty()) {
            reported.add(key);
            problems.add(key + " is missing. Set it in application.yml, or set " + Config.variable(key) + ".");
            return null;
        }
        return convert(key, text.get(), type);
    }

    /**
     * A key with a {@code @Default}.
     *
     * @param key          the full key
     * @param defaultValue the default, as written in {@code @Default}
     * @param type         its converter
     * @param <T>          the value type
     * @return the value, or the default
     */
    public <T> T value(String key, String defaultValue, ConfigType<T> type) {
        Optional<String> text = config.lookup(key);
        return text.isPresent() ? convert(key, text.get(), type) : convert(key + " (its @Default)", defaultValue, type);
    }

    /**
     * An {@code Optional} component.
     *
     * @param key  the full key
     * @param type its converter
     * @param <T>  the value type
     * @return the value, or empty when nothing sets it
     */
    public <T> Optional<T> optional(String key, ConfigType<T> type) {
        return config.lookup(key).map(text -> convert(key, text, type));
    }

    /**
     * A list: YAML items ({@code key[0]}, {@code key[1]}) or one comma-separated value, as an
     * environment variable gives it.
     *
     * @param key  the full key
     * @param type the items' converter
     * @param <T>  the item type
     * @return the items, empty when nothing sets the key
     */
    public <T> List<T> list(String key, ConfigType<T> type) {
        List<String> items = config.getList(key);
        if (items.isEmpty()) {
            items = config.lookup(key).map(v -> java.util.Arrays.stream(v.split(",")).map(String::strip)
                .filter(s -> !s.isEmpty()).toList()).orElse(List.of());
        }
        List<T> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            out.add(convert(key + "[" + i + "]", items.get(i), type));
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * A set, read like {@link #list}; repeated items count once.
     *
     * @param key  the full key
     * @param type the items' converter
     * @param <T>  the item type
     * @return the items in order, empty when nothing sets the key
     */
    public <T> Set<T> set(String key, ConfigType<T> type) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(list(key, type)));
    }

    /**
     * A map of every key below {@code key}: {@code payments.headers.X-Request-Id: abc} is the entry
     * {@code X-Request-Id → abc}.
     *
     * @param key  the full key
     * @param type the values' converter
     * @param <T>  the value type
     * @return the entries in key order, empty when there are none
     */
    public <T> Map<String, T> map(String key, ConfigType<T> type) {
        Map<String, T> out = new LinkedHashMap<>();
        for (String candidate : config.keys()) {
            if (candidate.startsWith(key + ".")) {
                config.get(candidate).ifPresent(text -> out.put(candidate.substring(key.length() + 1), convert(candidate, text, type)));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Whether everything read so far is valid, so nested records can be built.
     *
     * @return true when no problem was recorded
     */
    public boolean ok() {
        return problems.isEmpty();
    }

    /**
     * Adds the validation annotations' violations and the unknown keys under the prefix, then
     * throws if anything is wrong. Call it before building the record.
     *
     * @param violations what the record's constraint checks found, with keys as field names
     * @throws ConfigException listing every problem
     */
    public void finish(Violations violations) {
        for (Violation v : violations.list()) {
            if (reported.contains(v.field())) {
                continue;
            }
            String shown = config.lookup(v.field()).map(text -> ", but is '" + shown(v.field(), text) + "'" + from(v.field())).orElse("");
            problems.add(v.field() + " " + v.message() + shown + ".");
        }
        for (String candidate : config.keys()) {
            if (!candidate.equals(prefix) && !candidate.startsWith(prefix + ".")) {
                continue;
            }
            if (keys.stream().noneMatch(k -> k.covers(candidate))) {
                problems.add(candidate + " isn't a key of " + record + from(candidate) + ". " + suggestion(candidate));
            }
        }
        if (!problems.isEmpty()) {
            StringBuilder message = new StringBuilder(record + " (" + prefix + ".*) has "
                + (problems.size() == 1 ? "a problem" : problems.size() + " problems") + ":");
            problems.forEach(p -> message.append("\n  - ").append(p));
            throw new ConfigException(message.toString());
        }
    }

    private <T> T convert(String key, String text, ConfigType<T> type) {
        try {
            return type.converter().convert(text);
        } catch (Exception e) {
            reported.add(key);
            problems.add(key + " must be " + type.expected() + ", but is '" + shown(key, text) + "'" + from(key) + ".");
            return null;
        }
    }

    /** The value for a message, or {@code ******} for a secret. */
    private String shown(String key, String text) {
        return config.isSecret(key) ? "******" : text;
    }

    private String from(String key) {
        return config.lookupSource(key).map(s -> " (from " + s + ")").orElse("");
    }

    private String suggestion(String unknown) {
        String bare = unknown.replaceAll("\\[\\d+]$", "");
        String kebab = kebab(bare);
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (ConfigKey k : keys) {
            int d = kebab.equals(k.key()) ? 0 : distance(bare, k.key());
            if (d < bestDistance) {
                bestDistance = d;
                best = k.key();
            }
        }
        if (best != null && bestDistance <= Math.max(2, best.length() / 4)) {
            return "Did you mean " + best + "?";
        }
        return "Remove it, or add a component for it to " + record + ".";
    }

    /** {@code gatewayUrl} → {@code gateway-url}, for keys written in camel case. */
    private static String kebab(String key) {
        return key.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(java.util.Locale.ROOT);
    }

    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
