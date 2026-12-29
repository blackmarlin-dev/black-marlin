package dev.blackmarlin.core.config;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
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
 *   <li>secrets: files in {@code marlin.secrets.dirs} ({@code /run/secrets} when it exists), then
 *       each {@link SecretSource}, such as marlin-secrets' encrypted {@code secrets-<profile>.yml}</li>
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
    // Keys @Config records read as Secret, registered as readers are created.
    private static final Set<String> SECRET_TYPED = ConcurrentHashMap.newKeySet();
    private static final long MAX_SECRET_FILE = 1024 * 1024;

    /**
     * What secret sources set: keys they added (masked), files named like environment variables
     * (for keys no YAML line mentions), and the folders read, which a reload watches.
     */
    private record Secrets(Set<String> keys, Map<String, String> vars, Map<String, String> varSources, List<Path> dirs,
                           List<java.time.Duration> polls) {
    }

    private final Map<String, String> values;
    private final Map<String, String> sources;
    /** Keys whose value is one placeholder, such as {@code ${ANTHROPIC_MODEL:}}, and the variable it reads. */
    private final Map<String, String> readsFrom;
    private final List<String> profiles;
    // Environment variables and .env entries, for keys no file mentions (see lookup).
    private final Map<String, String> env;
    private final Map<String, String> dotenv;
    // What it was loaded from, so a reload reads the same files again.
    private final Path workingDir;
    private final String[] args;
    private final ClassLoader loader;
    private final Secrets secrets;
    // Shared by every version of the config, so a reload reaches watchers registered at startup.
    private final List<Watch> watches;

    private Config(Map<String, String> values, Map<String, String> sources, List<String> profiles,
                   Map<String, String> env, Map<String, String> dotenv, Path workingDir, String[] args, ClassLoader loader,
                   Secrets secrets, List<Watch> watches, Map<String, String> readsFrom) {
        this.readsFrom = Map.copyOf(readsFrom);
        this.secrets = secrets;
        this.watches = watches;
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
        return load(workingDir, args, env, loader, new java.util.concurrent.CopyOnWriteArrayList<>());
    }

    private static Config load(Path workingDir, String[] args, Map<String, String> env, ClassLoader loader, List<Watch> watches) {
        List<String> profiles = Profiles.resolve(args, env);
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();

        put(values, sources, Map.of(
            "marlin.server.host", "0.0.0.0",
            "marlin.server.port", String.valueOf(dev.blackmarlin.core.Marlin.DEFAULT_PORT),
            "marlin.server.shutdown-grace", "PT10S",
            "marlin.server.drain-delay", "PT0S"), "default");

        mergeYaml(values, sources, "application.yml", workingDir, loader, false, profiles);
        for (String profile : profiles) {
            mergeYaml(values, sources, "application-" + profile + ".yml", workingDir, loader, true, profiles);
        }
        Map<String, String> noDotenv = Map.of();
        for (String entry : perProfile(setting(IMPORT, args, env, noDotenv, values), profiles)) {
            importYaml(values, sources, entry, workingDir, loader);
        }

        List<String> envFiles = perProfile(setting(ENV_FILES, args, env, noDotenv, values).or(() -> Optional.of(".env,.env.{profile}")),
            profiles);
        Map<String, String> dotenv = Dotenv.load(workingDir, envFiles);
        Function<String, Optional<String>> setting = key -> setting(key, args, env, dotenv, values);
        Secrets secrets = loadSecrets(workingDir, profiles, loader, setting, values, sources);

        for (String key : List.copyOf(values.keySet())) {
            String envName = envName(key);
            if (env.containsKey(envName)) {
                values.put(key, env.get(envName));
                sources.put(key, "environment " + envName);
            } else if (dotenv.containsKey(envName)) {
                values.put(key, dotenv.get(envName));
                sources.put(key, ".env " + envName);
            } else if (secrets.vars().containsKey(envName)) {
                values.put(key, secrets.vars().get(envName));
                sources.put(key, secrets.varSources().get(envName));
                secrets.keys().add(key);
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
        // Secret values are taken as written: a generated password may contain ${.
        // An AOT training run (ADR 0046) builds in an image without production's settings, so a
        // placeholder that isn't set reads as empty there instead of stopping startup.
        Map<String, String> lookup = new LinkedHashMap<>(dotenv);
        lookup.putAll(env);
        boolean training = setting.apply("marlin.aot.train").map("true"::equalsIgnoreCase).orElse(false);
        Map<String, String> readsFrom = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (!secrets.keys().contains(e.getKey())) {
                Matcher whole = PLACEHOLDER.matcher(e.getValue() == null ? "" : e.getValue().strip());
                if (whole.matches()) {
                    readsFrom.put(e.getKey(), whole.group(1));
                }
                e.setValue(resolvePlaceholders(e.getKey(), e.getValue(), lookup, values, 0, training));
            }
        }
        return new Config(values, sources, profiles, env, dotenv, workingDir, args, loader, secrets, watches, readsFrom);
    }

    /** A setting from the flags, environment, .env or the YAML read so far; a YAML list reads as comma-separated. */
    private static Optional<String> setting(String key, String[] args, Map<String, String> env, Map<String, String> dotenv,
                                            Map<String, String> values) {
        for (int i = args.length - 1; i >= 0; i--) {
            if (args[i].startsWith("--" + key + "=")) {
                return Optional.of(args[i].substring(key.length() + 3));
            }
        }
        String name = envName(key);
        if (env.containsKey(name)) {
            return Optional.of(env.get(name));
        }
        if (dotenv.containsKey(name)) {
            return Optional.of(dotenv.get(name));
        }
        if (values.containsKey(key)) {
            return Optional.of(values.get(key));
        }
        List<String> items = new java.util.ArrayList<>();
        for (int i = 0; values.containsKey(key + "[" + i + "]"); i++) {
            items.add(values.get(key + "[" + i + "]"));
        }
        return items.isEmpty() ? Optional.empty() : Optional.of(String.join(",", items));
    }

    /** Reads secret files, then every SecretSource, into values. */
    private static Secrets loadSecrets(Path workingDir, List<String> profiles, ClassLoader loader,
                                       Function<String, Optional<String>> setting, Map<String, String> values,
                                       Map<String, String> sources) {
        Secrets secrets = new Secrets(new HashSet<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new java.util.ArrayList<>(),
            new java.util.ArrayList<>());
        Optional<String> dirs = setting.apply("marlin.secrets.dirs");
        if (dirs.isPresent()) {
            for (String dir : dirs.get().split(",")) {
                if (dir.isBlank()) {
                    continue;
                }
                Path folder = workingDir.resolve(dir.strip());
                if (!Files.isDirectory(folder)) {
                    throw new ConfigException("marlin.secrets.dirs lists " + dir.strip() + ", which isn't a folder"
                        + (folder.isAbsolute() ? "" : " (looked in " + folder.toAbsolutePath() + ")")
                        + ". Fix the path, or remove it from marlin.secrets.dirs.");
                }
                secrets.dirs().add(folder);
            }
        } else if (Files.isDirectory(Path.of("/run/secrets"))) {
            secrets.dirs().add(Path.of("/run/secrets"));
        }
        for (Path folder : secrets.dirs()) {
            readSecretFiles(folder, values, sources, secrets);
        }

        SecretSource.Context context = new SecretSource.Context(workingDir, List.copyOf(profiles), loader, setting);
        SecretSource.Sink sink = new SecretSource.Sink() {
            @Override
            public void put(String key, String value, String source) {
                values.put(key, value);
                sources.put(key, source);
                secrets.keys().add(key);
            }

            @Override
            public void putVariable(String name, String value, String source) {
                String variable = name.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
                secrets.vars().put(variable, value);
                secrets.varSources().put(variable, source);
            }
        };
        boolean installed = false;
        for (SecretSource source : ServiceLoader.load(SecretSource.class, loader)) {
            installed = true;
            source.load(context, sink);
            source.poll(context).filter(d -> d.isPositive()).ifPresent(secrets.polls()::add);
        }
        if (!installed) {
            for (String profile : profiles) {
                String name = "secrets-" + profile + ".yml";
                if (loader.getResource(name) != null || Files.isRegularFile(workingDir.resolve("config").resolve(name))) {
                    throw new ConfigException(name + " holds encrypted secrets, but marlin-secrets, which decrypts them,"
                        + " isn't installed. Run `marlin add secrets`, or add dev.blackmarlin:marlin-secrets to the dependencies.");
                }
            }
        }
        return secrets;
    }

    /**
     * One key per file, as Docker and Kubernetes mount secrets. A name with a dot is the key
     * ({@code payments.api-key}); any other name is matched like an environment variable
     * ({@code PAYMENTS_API_KEY} or {@code payments_api_key}). One trailing newline is dropped.
     */
    private static void readSecretFiles(Path folder, Map<String, String> values, Map<String, String> sources, Secrets secrets) {
        List<Path> files;
        try (Stream<Path> list = Files.list(folder)) {
            files = list.sorted().toList();
        } catch (IOException e) {
            throw new ConfigException("Cannot list the secrets folder " + folder + ": " + e.getMessage()
                + ". Check that the app's user can read it.", e);
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            // Kubernetes keeps ..data and timestamped folders next to the files it mounts.
            if (name.startsWith(".") || !Files.isRegularFile(file)) {
                continue;
            }
            String value;
            try {
                if (Files.size(file) > MAX_SECRET_FILE) {
                    throw new ConfigException("The secret file " + file + " is larger than 1 MB. Secret files hold one value each;"
                        + " move other files out of " + folder + ".");
                }
                value = Files.readString(file);
            } catch (IOException e) {
                throw new ConfigException("Cannot read the secret file " + file + ": " + e.getMessage()
                    + ". Check that the app's user can read it.", e);
            }
            value = value.endsWith("\r\n") ? value.substring(0, value.length() - 2)
                : value.endsWith("\n") ? value.substring(0, value.length() - 1) : value;
            String source = "secret file " + file;
            if (name.contains(".")) {
                values.put(name, value);
                sources.put(name, source);
                secrets.keys().add(name);
            } else {
                String variable = name.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
                secrets.vars().put(variable, value);
                secrets.varSources().put(variable, source);
            }
        }
    }

    private static void mergeYaml(Map<String, String> values, Map<String, String> sources, String name,
                                  Path workingDir, ClassLoader loader, boolean required, List<String> profiles) {
        boolean found = false;
        try (InputStream in = loader.getResourceAsStream(name)) {
            if (in != null) {
                merge(values, sources, Yaml.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), name), name);
                found = true;
            }
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + name + " from the classpath", e);
        }
        Path external = workingDir.resolve("config").resolve(name);
        if (Files.isRegularFile(external)) {
            try {
                merge(values, sources, Yaml.parse(Files.readString(external), external.toString()), "config/" + name);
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

    /** Merges a YAML file over the values so far: a list it sets replaces the earlier list instead of merging by position. */
    private static void merge(Map<String, String> values, Map<String, String> sources, Map<String, String> add, String source) {
        for (String key : add.keySet()) {
            int bracket = key.indexOf('[');
            String base = bracket < 0 ? key : key.substring(0, bracket);
            java.util.function.Predicate<String> replaced = k -> k.startsWith(base + "[") || bracket >= 0 && k.equals(base);
            values.keySet().removeIf(replaced);
            sources.keySet().removeIf(replaced);
        }
        put(values, sources, add, source);
    }

    /** The setting that adds YAML files after the profile files. */
    static final String IMPORT = "marlin.config.import";
    /** The setting that lists the .env files, later ones winning. */
    static final String ENV_FILES = "marlin.config.env-files";

    /** A comma-separated setting's entries, with an entry holding {profile} repeated for each active profile. */
    private static List<String> perProfile(Optional<String> setting, List<String> profiles) {
        List<String> out = new java.util.ArrayList<>();
        for (String entry : setting.map(s -> s.split(",")).orElse(new String[0])) {
            String item = entry.strip();
            if (item.isEmpty()) {
                continue;
            }
            if (item.contains("{profile}")) {
                profiles.forEach(p -> out.add(item.replace("{profile}", p)));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    /** Reads one marlin.config.import entry: a path from the working directory, or classpath:, either after optional:. */
    private static void importYaml(Map<String, String> values, Map<String, String> sources, String entry, Path workingDir,
                                   ClassLoader loader) {
        boolean optional = entry.startsWith("optional:");
        String target = optional ? entry.substring("optional:".length()).strip() : entry;
        String text;
        String where;
        try {
            if (target.startsWith("classpath:")) {
                String name = target.substring("classpath:".length()).replaceFirst("^/", "");
                try (InputStream in = loader.getResourceAsStream(name)) {
                    text = in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                where = name + " on the classpath";
            } else {
                Path file = workingDir.resolve(target);
                text = Files.isRegularFile(file) ? Files.readString(file) : null;
                where = file.toAbsolutePath().normalize().toString();
            }
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + target + ", listed in " + IMPORT, e);
        }
        if (text == null) {
            if (optional) {
                return;
            }
            throw new ConfigException(IMPORT + " lists " + target + ", which doesn't exist (looked for " + where
                + "). Fix the path, or write optional:" + target + " to skip it when it's missing.");
        }
        Map<String, String> add = Yaml.parse(text, target);
        if (add.keySet().stream().anyMatch(k -> k.equals(IMPORT) || k.startsWith(IMPORT + "["))) {
            throw new ConfigException(target + " sets " + IMPORT + ", but an imported file can't import more files. Move the"
                + " import to application.yml or a profile file.");
        }
        merge(values, sources, add, target);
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
                                              Map<String, String> values, int depth, boolean unsetIsEmpty) {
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
                if (fallback == null && unsetIsEmpty) {
                    fallback = "";
                }
                if (fallback == null) {
                    throw new ConfigException("Config key '" + key + "' uses ${" + name
                        + "}, which isn't set. Set " + name + " in the environment or .env, or add a default: ${"
                        + name + ":value}.");
                }
                replacement = fallback;
            }
            replacement = resolvePlaceholders(key, replacement, lookup, values, depth + 1, unsetIsEmpty);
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
     * A duration written as {@code 500ms}, {@code 10s}, {@code 2m}, {@code 1h}, {@code 90d}, or in ISO-8601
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
        var m = java.util.regex.Pattern.compile("(\\d+)\\s*(ms|s|m|h|d)").matcher(text.trim().toLowerCase(java.util.Locale.ROOT));
        if (!m.matches()) {
            return java.time.Duration.parse(text.trim());
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "ms" -> java.time.Duration.ofMillis(n);
            case "s" -> java.time.Duration.ofSeconds(n);
            case "m" -> java.time.Duration.ofMinutes(n);
            case "h" -> java.time.Duration.ofHours(n);
            default -> java.time.Duration.ofDays(n);
        };
    }

    /**
     * A key's value converted as a {@code @Config} record component would be, read like
     * {@link #lookup}: {@code config.get("payments.timeout", Duration.class)}. Prefer a record when
     * a feature reads several keys: its keys are checked at build time and listed by {@code marlin config}.
     *
     * @param key  the config key
     * @param type the class to convert to, such as {@code Duration.class} or {@code int.class}
     * @param <T>  the type
     * @return the value, or empty when nothing sets the key
     * @throws ConfigException when the value doesn't convert, naming the key, the value and its source
     */
    public <T> Optional<T> get(String key, Class<T> type) {
        ConfigType<T> converter = ConfigType.of(type);
        return lookup(key).map(text -> {
            try {
                return converter.converter().convert(text);
            } catch (Exception e) {
                throw new ConfigException(key + " must be " + converter.expected() + ", but is '" + (isSecret(key) ? "******" : text)
                    + "'" + lookupSource(key).map(s -> " (from " + s + ")").orElse("") + ".");
            }
        });
    }

    /**
     * A key's value converted like {@link #get(String, Class)}, or a failure naming the key and the
     * variable that sets it.
     *
     * @param key  the config key
     * @param type the class to convert to
     * @param <T>  the type
     * @return the value
     */
    public <T> T require(String key, Class<T> type) {
        return get(key, type).orElseThrow(() -> missing(key));
    }

    /** Returns the value or fails with a message naming the key and the variable that sets it. */
    public String require(String key) {
        return get(key).orElseThrow(() -> missing(key));
    }

    /**
     * The error for a required key without a value. When the YAML reads the key from a variable,
     * as {@code model: ${ANTHROPIC_MODEL:}} does, the fix is to set that variable.
     */
    private ConfigException missing(String key) {
        String variable = readsFrom.get(key);
        if (variable != null && !variable.equals(envName(key))) {
            return new ConfigException("Missing required config key '" + key + "'. Set " + variable
                + " in the environment or .env: " + sources.getOrDefault(key, "application.yml")
                + " reads the key from ${" + variable + "}.");
        }
        return new ConfigException("Missing required config key '" + key
            + "'. Set it in application.yml or as the environment variable " + envName(key) + ".");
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
        String fallback = env.containsKey(name) ? env.get(name)
            : dotenv.containsKey(name) ? dotenv.get(name) : secrets.vars().get(name);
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
        if (dotenv.containsKey(name)) {
            return Optional.of(".env " + name);
        }
        return Optional.ofNullable(secrets.varSources().get(name));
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
        return load(workingDir, args, env, loader, watches);
    }

    /** A watcher and the keys it takes without a restart. */
    record Watch(List<String> keys, ConfigChange change) {
        boolean covers(String key) {
            return keys.contains(key)
                || keys.stream().anyMatch(k -> k.endsWith(".*") && key.startsWith(k.substring(0, k.length() - 1)));
        }

        /** The changed keys this watcher takes: its own keys in their order, then those under a pattern. */
        List<String> of(java.util.Collection<String> changed) {
            List<String> named = new java.util.ArrayList<>(keys.stream().filter(changed::contains).toList());
            changed.stream().filter(k -> !named.contains(k) && covers(k)).sorted().forEach(named::add);
            return named;
        }
    }

    /**
     * Registers how a component takes new values for keys it read from this config, so they change
     * without a restart. Framework modules call it for credentials: {@code Db} for
     * {@code db.password}, {@code JwtAuthenticator} for {@code auth.jwt-secret}. Every version of
     * the config shares the watchers.
     *
     * @param keys   the keys, such as {@code db.user} and {@code db.password}; {@code prefix.*}
     *               covers every key under a prefix, including ones added later
     * @param change checks and applies new values
     */
    public void watch(List<String> keys, ConfigChange change) {
        watches.add(new Watch(List.copyOf(keys), java.util.Objects.requireNonNull(change, "change")));
    }

    /** The watchers, for the reloader. */
    List<Watch> watches() {
        return watches;
    }

    /**
     * Whether a watcher takes this key without a restart.
     *
     * @param key the config key
     * @return true when a component registered it with {@link #watch}
     */
    public boolean watched(String key) {
        return watches.stream().anyMatch(w -> w.covers(key));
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
     * Whether a key's value is shown as {@code ******}: its name looks secret (it contains secret,
     * password, token, key or credential), or a {@code @Config} record reads it as a
     * {@link Secret}. {@link #isSecret(String)} also knows the keys secret sources set.
     *
     * @param key the config key
     * @return true when the value should be hidden
     */
    public static boolean isSecretKey(String key) {
        if (looksSecret(key)) {
            return true;
        }
        for (String secret : SECRET_TYPED) {
            if (key.equals(secret) || key.startsWith(secret + "[") || key.startsWith(secret + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether this config hides a key's value: {@link #isSecretKey(String)}, or a secret file or
     * {@link SecretSource} set it.
     *
     * @param key the config key
     * @return true when the value should be hidden
     */
    public boolean isSecret(String key) {
        return isSecretKey(key) || secrets.keys().contains(key) || secrets.vars().containsKey(envName(key));
    }

    /**
     * Keys that secret files and {@link SecretSource}s set, for reports such as the config check.
     * Values named like environment variables count once a key reads them.
     *
     * @return the keys, sorted
     */
    public java.util.SortedSet<String> storedSecrets() {
        return new java.util.TreeSet<>(secrets.keys());
    }

    /**
     * Folders secret files are read from, which a reload watches.
     *
     * @return the folders, possibly none
     */
    public List<Path> secretDirs() {
        return List.copyOf(secrets.dirs());
    }

    /**
     * How often a secret store asks to be read again, the shortest when there are several.
     *
     * @return the interval, or empty when no source polls
     */
    public Optional<java.time.Duration> secretsPoll() {
        return secrets.polls().stream().min(java.util.Comparator.naturalOrder());
    }

    /**
     * Masks a key, and the keys under it, everywhere config is shown. {@code @Config} records call
     * it for {@link Secret} components; features call it for keys they read as secrets, such as
     * {@code marlin.ops.otlp.headers}.
     *
     * @param key the key, or the prefix of a map of keys
     */
    public static void markSecret(String key) {
        SECRET_TYPED.add(key);
    }

    private static boolean looksSecret(String key) {
        String lower = key.toLowerCase();
        return SECRET_HINTS.stream().anyMatch(lower::contains);
    }
}
