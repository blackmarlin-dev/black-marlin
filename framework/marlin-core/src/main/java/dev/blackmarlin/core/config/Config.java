package dev.blackmarlin.core.config;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Application configuration, loaded once at startup.
 *
 * <p>Precedence, lowest to highest:
 * <ol>
 *   <li>built-in defaults</li>
 *   <li>{@code application.yml}</li>
 *   <li>{@code application-<profile>.yml} for each active profile, in order</li>
 *   <li>{@code .env}, then {@code .env.<profile>}</li>
 *   <li>environment variables</li>
 *   <li>command-line flags such as {@code --marlin.server.port=9000}</li>
 * </ol>
 *
 * <p>YAML files are read from the classpath and, when present, from {@code ./config/}. A key such
 * as {@code marlin.server.port} is overridden by the variable {@code MARLIN_SERVER_PORT}. Values
 * may use {@code ${NAME}} or {@code ${NAME:default}} placeholders.
 */
public final class Config {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)(?::([^}]*))?}");
    private static final List<String> SECRET_HINTS = List.of("secret", "password", "token", "key", "credential");

    private final Map<String, String> values;
    private final Map<String, String> sources;
    private final List<String> profiles;
    // Environment variables and .env entries, for keys no file mentions (see lookup).
    private final Map<String, String> env;
    private final Map<String, String> dotenv;
    // What it was loaded from, so a reload reads the same files again.
    private final Path workingDir;
    private final String[] args;
    private final ClassLoader loader;

    private Config(Map<String, String> values, Map<String, String> sources, List<String> profiles,
                   Map<String, String> env, Map<String, String> dotenv, Path workingDir, String[] args, ClassLoader loader) {
        this.workingDir = workingDir;
        this.args = args.clone();
        this.loader = loader;
        this.values = Collections.unmodifiableMap(values);
        this.sources = Collections.unmodifiableMap(sources);
        this.profiles = profiles;
        this.env = Map.copyOf(env);
        this.dotenv = Map.copyOf(dotenv);
    }

    /** Loads config from the classpath, ./config, .env files, the environment and the arguments. */
    public static Config load(String[] args) {
        return load(Path.of("").toAbsolutePath(), args, System.getenv(), Config.class.getClassLoader());
    }

    /** Loads config with explicit inputs; used by tests. */
    public static Config load(Path workingDir, String[] args, Map<String, String> env, ClassLoader loader) {
        List<String> profiles = Profiles.resolve(args, env);
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();

        put(values, sources, Map.of(
            "marlin.server.host", "0.0.0.0",
            "marlin.server.port", "8080",
            "marlin.server.shutdown-grace", "PT10S",
            "marlin.server.drain-delay", "PT0S"), "default");

        mergeYaml(values, sources, "application.yml", workingDir, loader, false, profiles);
        for (String profile : profiles) {
            mergeYaml(values, sources, "application-" + profile + ".yml", workingDir, loader, true, profiles);
        }

        Map<String, String> dotenv = Dotenv.load(workingDir, profiles);
        for (String key : List.copyOf(values.keySet())) {
            String envName = envName(key);
            if (env.containsKey(envName)) {
                values.put(key, env.get(envName));
                sources.put(key, "environment " + envName);
            } else if (dotenv.containsKey(envName)) {
                values.put(key, dotenv.get(envName));
                sources.put(key, ".env " + envName);
            }
        }

        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=") && !arg.startsWith("--profile=")) {
                int eq = arg.indexOf('=');
                String key = arg.substring(2, eq);
                if (key.contains(".")) {
                    values.put(key, arg.substring(eq + 1));
                    sources.put(key, "command line");
                }
            }
        }

        // Placeholders resolve against real environment variables first, then .env, then other keys.
        Map<String, String> lookup = new LinkedHashMap<>(dotenv);
        lookup.putAll(env);
        for (Map.Entry<String, String> e : values.entrySet()) {
            e.setValue(resolvePlaceholders(e.getKey(), e.getValue(), lookup, values, 0));
        }
        return new Config(values, sources, profiles, env, dotenv, workingDir, args, loader);
    }

    private static void mergeYaml(Map<String, String> values, Map<String, String> sources, String name,
                                  Path workingDir, ClassLoader loader, boolean required, List<String> profiles) {
        boolean found = false;
        try (InputStream in = loader.getResourceAsStream(name)) {
            if (in != null) {
                put(values, sources, Yaml.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), name), name);
                found = true;
            }
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + name + " from the classpath", e);
        }
        Path external = workingDir.resolve("config").resolve(name);
        if (Files.isRegularFile(external)) {
            try {
                put(values, sources, Yaml.parse(Files.readString(external), external.toString()), "config/" + name);
                found = true;
            } catch (IOException e) {
                throw new ConfigException("Cannot read " + external, e);
            }
        }
        if (required && !found) {
            String profile = name.substring("application-".length(), name.length() - ".yml".length());
            throw new ConfigException("Profile '" + profile + "' has no " + name
                + " on the classpath or in ./config. Available profiles: " + availableProfiles(loader)
                + ". Active profiles: " + profiles + ".");
        }
    }

    private static void put(Map<String, String> values, Map<String, String> sources, Map<String, String> add, String source) {
        add.forEach((k, v) -> {
            values.put(k, v);
            sources.put(k, source);
        });
    }

    /** Lists profile names from application-*.yml files next to application.yml. */
    static TreeSet<String> availableProfiles(ClassLoader loader) {
        TreeSet<String> names = new TreeSet<>();
        URL base = loader.getResource("application.yml");
        if (base == null) {
            return names;
        }
        try {
            if ("file".equals(base.getProtocol())) {
                Path dir = Path.of(base.toURI()).getParent();
                try (Stream<Path> files = Files.list(dir)) {
                    files.map(p -> p.getFileName().toString()).forEach(f -> addProfile(names, f));
                }
            } else if ("jar".equals(base.getProtocol())) {
                var connection = (JarURLConnection) base.openConnection();
                connection.getJarFile().stream().forEach(entry -> addProfile(names, entry.getName()));
            }
        } catch (Exception e) {
            // Listing is best effort; the error message still names the missing file.
        }
        return names;
    }

    private static void addProfile(TreeSet<String> names, String file) {
        if (file.startsWith("application-") && file.endsWith(".yml") && !file.contains("/")) {
            names.add(file.substring("application-".length(), file.length() - ".yml".length()));
        }
    }

    private static String resolvePlaceholders(String key, String value, Map<String, String> lookup,
                                              Map<String, String> values, int depth) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        if (depth > 10) {
            throw new ConfigException("Placeholder loop while resolving '" + key + "'");
        }
        Matcher m = PLACEHOLDER.matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String fallback = m.group(2);
            String replacement = lookup.get(name);
            if (replacement == null) {
                replacement = values.get(name);
            }
            if (replacement == null) {
                if (fallback == null) {
                    throw new ConfigException("Config key '" + key + "' uses ${" + name
                        + "}, which isn't set. Set " + name + " in the environment or .env, or add a default: ${"
                        + name + ":value}.");
                }
                replacement = fallback;
            }
            replacement = resolvePlaceholders(key, replacement, lookup, values, depth + 1);
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    static String envName(String key) {
        return key.toUpperCase().replace('.', '_').replace('-', '_').replace("[", "_").replace("]", "");
    }

    // ---------------------------------------------------------------- access

    public Optional<String> get(String key) {
        return Optional.ofNullable(values.get(key)).filter(v -> !v.isEmpty());
    }

    public String getString(String key, String defaultValue) {
        return get(key).orElse(defaultValue);
    }

    /**
     * A list: a YAML sequence ({@code key[0]}, {@code key[1]}, ...) or one comma-separated value,
     * which is how a list arrives from an environment variable. Blank items are dropped.
     *
     * @return the items in order, or an empty list when the key isn't set
     */
    public List<String> getList(String key) {
        Optional<String> joined = get(key);
        java.util.stream.Stream<String> items = joined.isPresent()
            ? java.util.Arrays.stream(joined.get().split(","))
            : java.util.stream.IntStream.iterate(0, i -> values.containsKey(key + "[" + i + "]"), i -> i + 1)
                .mapToObj(i -> values.get(key + "[" + i + "]"));
        return items.map(String::strip).filter(v -> !v.isEmpty()).toList();
    }

    public int getInt(String key, int defaultValue) {
        return get(key).map(v -> parse(key, v, Integer::parseInt, "a whole number")).orElse(defaultValue);
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        return get(key).map(v -> switch (v.toLowerCase()) {
            case "true", "yes", "on" -> true;
            case "false", "no", "off" -> false;
            default -> throw new ConfigException("Config key '" + key + "' must be true or false, but is '" + v
                + "' (from " + sources.get(key) + ")");
        }).orElse(defaultValue);
    }

    /**
     * A duration written as {@code 500ms}, {@code 10s}, {@code 2m}, {@code 1h}, or in ISO-8601
     * ({@code PT10S}).
     */
    public java.time.Duration getDuration(String key, java.time.Duration defaultValue) {
        return get(key).map(v -> parse(key, v, Config::duration, "a duration such as 500ms, 10s, 2m or PT10S"))
            .orElse(defaultValue);
    }

    /**
     * A size in bytes written as {@code 512B}, {@code 64KB}, {@code 10MB} or {@code 2GB}, or a plain
     * number of bytes. Units are binary: 1 KB is 1,024 bytes.
     *
     * @param key          the config key
     * @param defaultValue bytes when the key isn't set
     * @return the size in bytes
     */
    public long getSize(String key, long defaultValue) {
        return get(key).map(v -> parse(key, v, Config::parseSize, "a size such as 512KB, 10MB or 2GB")).orElse(defaultValue);
    }

    /**
     * Parses a size such as {@code 10MB}, as {@link #getSize} reads it.
     *
     * @param text the size: a whole number, optionally followed by B, KB, MB, GB or TB
     * @return the size in bytes
     * @throws IllegalArgumentException when the text isn't a size
     */
    public static long parseSize(String text) {
        var m = java.util.regex.Pattern.compile("(\\d+)\\s*(b|kb|mb|gb|tb)?").matcher(text.trim().toLowerCase(java.util.Locale.ROOT));
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a size: '" + text + "'. Write it like 512KB, 10MB or 2GB.");
        }
        long n = Long.parseLong(m.group(1));
        int shift = m.group(2) == null ? 0 : switch (m.group(2)) {
            case "kb" -> 10;
            case "mb" -> 20;
            case "gb" -> 30;
            case "tb" -> 40;
            default -> 0;
        };
        if (shift > 0 && n > (Long.MAX_VALUE >> shift)) {
            throw new IllegalArgumentException("Size '" + text + "' is too large.");
        }
        return n << shift;
    }

    /**
     * Writes a byte count the way sizes are configured, such as {@code 10MB}, rounding down to
     * one decimal: {@code 1.5MB}.
     *
     * @param bytes the size in bytes
     * @return the size for messages
     */
    public static String formatSize(long bytes) {
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        double rounded = Math.floor(value * 10) / 10;
        return (rounded == Math.floor(rounded) ? String.valueOf((long) rounded) : String.valueOf(rounded)) + units[unit];
    }

    /**
     * Parses a duration such as {@code 500ms}, {@code 10s}, {@code 2m}, {@code 1h} or {@code PT10S},
     * as {@link #getDuration} reads it.
     *
     * @param text the duration
     * @return the duration
     * @throws RuntimeException when the text isn't a duration
     */
    public static java.time.Duration parseDuration(String text) {
        return duration(text);
    }

    private static java.time.Duration duration(String text) {
        var m = java.util.regex.Pattern.compile("(\\d+)\\s*(ms|s|m|h)").matcher(text.trim().toLowerCase(java.util.Locale.ROOT));
        if (!m.matches()) {
            return java.time.Duration.parse(text.trim());
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "ms" -> java.time.Duration.ofMillis(n);
            case "s" -> java.time.Duration.ofSeconds(n);
            case "m" -> java.time.Duration.ofMinutes(n);
            default -> java.time.Duration.ofHours(n);
        };
    }

    /** Returns the value or fails with a message naming the key and the variable that sets it. */
    public String require(String key) {
        return get(key).orElseThrow(() -> new ConfigException("Missing required config key '" + key
            + "'. Set it in application.yml or as the environment variable " + envName(key) + "."));
    }

    private <T> T parse(String key, String value, java.util.function.Function<String, T> parser, String expected) {
        try {
            return parser.apply(value);
        } catch (RuntimeException e) {
            throw new ConfigException("Config key '" + key + "' must be " + expected + ", but is '" + value
                + "' (from " + sources.get(key) + ")");
        }
    }

    /**
     * A key's value like {@link #get}, or, when no file or flag sets the key, the environment
     * variable or {@code .env} entry named after it ({@code payments.gateway-url} is
     * {@code PAYMENTS_GATEWAY_URL}). Typed {@code @Config} records read their keys this way, so a
     * deployment can set any of them without a YAML line.
     *
     * @param key the config key
     * @return the value, or empty when nothing sets it
     */
    public Optional<String> lookup(String key) {
        Optional<String> value = get(key);
        if (value.isPresent() || values.containsKey(key)) {
            return value;
        }
        String name = envName(key);
        String fallback = env.containsKey(name) ? env.get(name) : dotenv.get(name);
        return Optional.ofNullable(fallback).filter(v -> !v.isEmpty());
    }

    /**
     * Where {@link #lookup} found a key, for messages: a file, {@code environment NAME},
     * {@code .env NAME} or {@code command line}.
     *
     * @param key the config key
     * @return the source, or empty when nothing sets the key
     */
    public Optional<String> lookupSource(String key) {
        if (values.containsKey(key)) {
            return source(key);
        }
        String name = envName(key);
        if (env.containsKey(name)) {
            return Optional.of("environment " + name);
        }
        return dotenv.containsKey(name) ? Optional.of(".env " + name) : Optional.empty();
    }

    /**
     * The environment variable that sets a key: {@code payments.gateway-url} is
     * {@code PAYMENTS_GATEWAY_URL}.
     *
     * @param key the config key
     * @return the variable's name
     */
    public static String variable(String key) {
        return envName(key);
    }

    /**
     * Every key set by a file or a command-line flag, including list items such as
     * {@code key[0]}. Keys set only by environment variables aren't listed.
     *
     * @return the keys, sorted
     */
    public java.util.SortedSet<String> keys() {
        return Collections.unmodifiableSortedSet(new TreeSet<>(values.keySet()));
    }

    /**
     * Reads the same files, environment and arguments again, for a reload. The environment is
     * the one the app started with: a running process can't see new variables.
     *
     * @return the config as the files say now
     * @throws ConfigException when a file can't be read or a placeholder isn't set
     */
    public Config reload() {
        return load(workingDir, args, env, loader);
    }

    /**
     * The folder {@code ./config} is read from.
     *
     * @return the working directory the config was loaded in
     */
    public Path workingDir() {
        return workingDir;
    }

    /** Active profiles in order, for example {@code [prod, eu]}. */
    public List<String> profiles() {
        return profiles;
    }

    public boolean hasProfile(String profile) {
        return profiles.contains(profile);
    }

    /** Where a key's effective value came from, for example {@code application-prod.yml}. */
    public Optional<String> source(String key) {
        return Optional.ofNullable(sources.get(key));
    }

    /** All keys with effective values. Secret-looking keys are masked. */
    public Map<String, String> describe() {
        Map<String, String> out = new LinkedHashMap<>();
        new TreeSet<>(values.keySet()).forEach(k -> out.put(k, isSecret(k) ? "******" : values.get(k)));
        return out;
    }

    /** All keys with their sources, for {@code marlin config} and the Dev UI. */
    public Map<String, String> sources() {
        return sources;
    }

    /**
     * Whether a key's name looks secret (it contains secret, password, token, key or credential),
     * so its value is shown as {@code ******}.
     *
     * @param key the config key
     * @return true when the value should be hidden
     */
    public static boolean isSecretKey(String key) {
        return isSecret(key);
    }

    private static boolean isSecret(String key) {
        String lower = key.toLowerCase();
        return SECRET_HINTS.stream().anyMatch(lower::contains);
    }
}
