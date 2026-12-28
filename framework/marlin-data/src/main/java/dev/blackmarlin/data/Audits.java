package dev.blackmarlin.data;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.inject.Container;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Which tables are audited and at what level: those with {@code @Audited}, and those
 * {@code marlin.audit} names (ADR 0090). The wiring asks it once per repository at startup, and
 * builds the repository whose SQL writes that level's entries, so a write costs the same as with
 * {@code @Audited}. The choice isn't live: a reload that changes {@code marlin.audit} waits for a
 * restart.
 *
 * <pre>{@code
 * marlin:
 *   audit:
 *     tables: all            # or [orders, payments]
 *     level: advanced        # basic (the default) or advanced, for the tables named here
 *     levels:
 *       payments: advanced   # a level for one table, which also audits it
 *     enabled: false         # everything off, @Audited too; refused in prod
 * }</pre>
 *
 * Config adds tables and raises levels; it never audits less than the code says.
 */
public final class Audits {

    private static final String PREFIX = "marlin.audit.";
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.data");

    private final boolean enabled;
    private final boolean all;
    private final Set<String> named;
    private final Audited.Level level;
    private final Map<String, Audited.Level> levels;
    /** The table each repository writes, with the level chosen and why, in wiring order. */
    private final Map<String, String> chosen = new LinkedHashMap<>();
    /** Tables whose records are {@code @NotAudited}, by table, naming the record. */
    private final Map<String, String> excluded = new LinkedHashMap<>();
    private boolean checked;

    Audits(Config config) {
        this.enabled = config.getBoolean(PREFIX + "enabled", true);
        if (!enabled && config.hasProfile("prod")) {
            throw new ConfigException("marlin.audit.enabled is false in the prod profile, which would stop recording audit"
                + " entries without anything failing. Remove it from the prod config; turn auditing off only for test or dev"
                + " runs.");
        }
        List<String> tables = config.getList(PREFIX + "tables");
        this.all = tables.size() == 1 && tables.getFirst().equalsIgnoreCase("all");
        this.named = all ? Set.of() : new LinkedHashSet<>(tables);
        if (!all && named.stream().anyMatch(t -> t.equalsIgnoreCase("all"))) {
            throw new ConfigException("marlin.audit.tables lists all beside other tables (" + String.join(", ", tables)
                + "). Write `tables: all` alone, or list the tables.");
        }
        this.level = level(config, PREFIX + "level", Audited.Level.BASIC);
        Map<String, Audited.Level> byTable = new LinkedHashMap<>();
        for (String key : config.keys()) {
            if (key.startsWith(PREFIX + "levels.")) {
                byTable.put(key.substring((PREFIX + "levels.").length()), level(config, key, null));
            }
        }
        this.levels = byTable;
    }

    /** The app's audit settings, read from its config on first use. */
    public static Audits of(Container container) {
        synchronized (container) {
            return container.find(Audits.class).orElseGet(() -> {
                Audits audits = new Audits(container.get(Config.class));
                container.register(Audits.class, audits);
                return audits;
            });
        }
    }

    /**
     * The repository for {@code table}, built at the higher of the level its record's
     * {@code @Audited} gives and the level config gives, or unaudited when neither audits it or
     * {@code marlin.audit.enabled} is false.
     *
     * @param table    the table the repository writes
     * @param coded    the record's {@code @Audited} level, or null when it has none
     * @param plain    the repository that writes no entries
     * @param basic    the repository that writes basic entries
     * @param advanced the repository that writes advanced entries
     */
    public synchronized <T> T repository(String table, Audited.Level coded, Supplier<? extends T> plain,
                                         Supplier<? extends T> basic, Supplier<? extends T> advanced) {
        Audited.Level configured = max(levels.get(table), named(table) ? level : null);
        Audited.Level result = enabled ? max(coded, configured) : null;
        String why = !enabled ? "marlin.audit.enabled is false"
            : result == null ? null
            : coded != null && (configured == null || coded.compareTo(configured) >= 0) ? "@Audited"
            : levels.containsKey(table) ? "marlin.audit.levels" : "marlin.audit.tables";
        chosen.put(table, result == null ? (why == null ? "" : "not audited: " + why) : name(result) + ", " + why);
        return (result == null ? plain : result == Audited.Level.BASIC ? basic : advanced).get();
    }

    /**
     * The repository for a table whose record is {@code @NotAudited}, which config can't audit.
     *
     * @param table  the table
     * @param record the record's simple name, for the message
     */
    public synchronized <T> T notAudited(String table, String record, T repository) {
        excluded.put(table, record);
        return repository;
    }

    /**
     * At startup, once the modules are wired: checks the settings against the app's tables and
     * logs which are audited. In an app whose repositories can't audit, settings that name tables
     * stop it.
     *
     * @param tables the tables of the app's {@code @Table} records, read only when needed
     */
    static void startup(Container container, Config config, Supplier<Set<String>> tables) {
        Optional<Audits> audits = container.find(Audits.class);
        if (audits.isPresent()) {
            audits.get().check(tables);
        } else if (config.keys().stream().anyMatch(k -> k.startsWith(PREFIX + "tables") || k.startsWith(PREFIX + "levels."))) {
            new Audits(config).check(tables);
        }
    }

    /**
     * Checks the settings against the app's tables, then logs which are audited.
     *
     * @throws ConfigException for a table no record maps, a {@code @NotAudited} one, or settings
     *                         in an app whose repositories can't audit
     */
    synchronized void check(Supplier<Set<String>> tables) {
        if (checked) {
            return;
        }
        checked = true;
        Set<String> asked = new LinkedHashSet<>(named);
        asked.addAll(levels.keySet());
        if ((all || !asked.isEmpty()) && chosen.isEmpty() && excluded.isEmpty()) {
            throw new ConfigException("marlin.audit " + (all ? "audits all tables" : "names " + String.join(", ", asked))
                + ", but no repository in this app can write audit entries. Run `marlin add audit`, which adds marlin-audit"
                + " and the marlin_audit_log table, then `marlin db sync`, and build again.");
        }
        Set<String> known = asked.isEmpty() ? Set.of() : tables.get();
        for (String table : asked) {
            if (excluded.containsKey(table)) {
                throw new ConfigException("marlin.audit names " + table + ", but its record " + excluded.get(table) + " is"
                    + " @NotAudited. Remove @NotAudited from " + excluded.get(table) + ", or " + table + " from marlin.audit.");
            }
            if (!known.contains(table)) {
                throw new ConfigException("marlin.audit names " + table + ", but no @Table record in this app maps a table of"
                    + " that name. The tables are " + String.join(", ", known.stream().sorted().toList()) + ".");
            }
        }
        if (chosen.isEmpty()) {
            return;
        }
        List<String> audited = chosen.entrySet().stream()
            .filter(e -> !e.getValue().isEmpty() && !e.getValue().startsWith("not audited"))
            .map(e -> e.getKey() + " (" + e.getValue() + ")").toList();
        LOG.log(System.Logger.Level.INFO, !enabled ? "Auditing is off: marlin.audit.enabled is false."
            : audited.isEmpty() ? "No tables are audited."
            : "Audited tables: " + String.join(", ", audited) + ".");
    }

    /** Each table the repositories write, with its level and why, or empty when it isn't audited; for the Dev UI. */
    public synchronized Map<String, String> tables() {
        return Map.copyOf(chosen);
    }

    private boolean named(String table) {
        return all ? !excluded.containsKey(table) : named.contains(table);
    }

    private static Audited.Level max(Audited.Level a, Audited.Level b) {
        return a == null ? b : b == null ? a : a.compareTo(b) >= 0 ? a : b;
    }

    private static String name(Audited.Level level) {
        return level.name().toLowerCase(Locale.ROOT);
    }

    private static Audited.Level level(Config config, String key, Audited.Level fallback) {
        String text = config.get(key).map(String::strip).orElse(null);
        if (text == null || text.isEmpty()) {
            if (fallback == null) {
                throw new ConfigException(key + " has no value. Set it to basic or advanced.");
            }
            return fallback;
        }
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "basic" -> Audited.Level.BASIC;
            case "advanced" -> Audited.Level.ADVANCED;
            default -> throw new ConfigException(key + " is " + text + ". Set it to basic or advanced.");
        };
    }
}
