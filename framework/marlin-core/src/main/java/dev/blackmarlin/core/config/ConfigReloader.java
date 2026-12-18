package dev.blackmarlin.core.config;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.spi.Broadcast;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Reloads config while the app runs. A reload reads every source again, then reads every
 * {@code @Config} record with the same conversion, validation and unknown-key checks as startup.
 * If any record fails, nothing changes. Otherwise every {@link Live} value changes together, then
 * their listeners run. A changed key that no {@code Live} component reads is reported as needing a
 * restart, in the log and on {@code /health}.
 *
 * <p>Reloads happen when a file in {@code ./config} or a folder in {@code marlin.config.watch}
 * changes (Kubernetes updates mounted ConfigMaps and Secrets in place), when
 * {@link #reloadEverywhere()} is called on any instance, or when {@link #reload()} is called here.
 * Each reload that changes something gets a version, logged and audited with the changed keys and
 * a short hash of each new value, never the value.
 */
public final class ConfigReloader implements Lifecycle, HealthCheck, Broadcast.Subscriber {

    /** The broadcast channel that asks every instance to reload. */
    public static final String CHANNEL = "marlin.config.reload";
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.config");
    private static final int KEEP = 20;

    /**
     * What one reload did.
     *
     * @param version         the config version after it
     * @param at              when it ran
     * @param applied         false when a record failed and nothing changed
     * @param changed         every key whose value changed
     * @param live            the changed keys a {@code Live} component read, now in effect
     * @param restartRequired the changed keys read only at startup
     * @param hashes          a short SHA-256 of each changed key's new value, never the value; {@code secret} for secrets
     * @param error           why it was rejected, or null
     * @param trigger         what started it: a file, another instance, a call
     */
    public record Change(int version, Instant at, boolean applied, List<String> changed, List<String> live,
                         List<String> restartRequired, Map<String, String> hashes, String error, String trigger) {
    }

    private final Config startup;
    private final Container container;
    private Config current;
    private Config previous;
    private int version = 1;
    private final Deque<Change> history = new ArrayDeque<>();
    private Broadcast broadcast;
    private volatile WatchService watcher;
    private Thread watchThread;
    private volatile Thread pollThread;

    /**
     * A reloader for an app's config; MarlinApp creates one and registers it.
     *
     * @param startup   the config the app started with
     * @param container the app's container, where {@code @Config} records are bound
     */
    public ConfigReloader(Config startup, Container container) {
        this.startup = startup;
        this.current = startup;
        this.container = container;
    }

    // ------------------------------------------------------------------ reloading

    /**
     * Reads every source again and applies the change, all or nothing.
     *
     * @return what changed, or why nothing did
     */
    public Change reload() {
        return reload("a call to reload()");
    }

    /**
     * Asks every instance to reload, through the app's {@code Broadcast} (Redis when
     * marlin-redis is installed). This instance reloads too.
     */
    public void reloadEverywhere() {
        Broadcast b = broadcast;
        if (b == null) {
            reload("reloadEverywhere()");
        } else {
            b.publish(CHANNEL, "reload");
        }
    }

    /**
     * Goes back to the config before the last applied change. It holds until the next reload, so
     * fix the files too, or the next change to them brings the values back.
     *
     * @return what changed
     * @throws IllegalStateException when there's no earlier version
     */
    public synchronized Change rollback() {
        if (previous == null) {
            throw new IllegalStateException("There's no earlier config version to go back to: no reload has changed anything yet.");
        }
        return apply(previous, "a rollback to the previous version");
    }

    private synchronized Change reload(String trigger) {
        Config fresh;
        try {
            fresh = current.reload();
        } catch (ConfigException e) {
            return rejected(e.getMessage(), trigger);
        }
        return apply(fresh, trigger);
    }

    private Change apply(Config fresh, String trigger) {
        List<String> changed = changedKeys(current, fresh);
        if (changed.isEmpty()) {
            return new Change(version, Instant.now(), true, List.of(), List.of(), restartRequired(), Map.of(), null, trigger);
        }
        // Read every record first; one failure leaves everything as it was.
        List<ConfigRecords.Bound<?>> bound = container.find(ConfigRecords.class).map(ConfigRecords::all).orElse(List.of());
        LiveChanges changes = new LiveChanges();
        List<String> problems = new ArrayList<>();
        for (ConfigRecords.Bound<?> b : bound) {
            try {
                queue(b, fresh, changes);
            } catch (ConfigException e) {
                problems.add(e.getMessage());
            }
        }
        // Components that take new credentials confirm them before anything changes.
        List<Config.Watch> watchers = fresh.watches().stream().filter(w -> changed.stream().anyMatch(w::covers)).toList();
        if (problems.isEmpty()) {
            for (Config.Watch w : watchers) {
                try {
                    w.change().check(fresh);
                } catch (Exception e) {
                    problems.add("The new " + String.join(", ", w.keys().stream().filter(changed::contains).toList())
                        + " didn't work: " + e.getMessage());
                }
            }
        }
        if (!problems.isEmpty()) {
            return rejected(String.join("\n", problems), trigger);
        }
        changes.apply();
        for (Config.Watch w : watchers) {
            try {
                w.change().apply(fresh);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "Applying the new " + String.join(", ", w.keys()) + " failed; the component"
                    + " may still use the old values until a restart: " + e.getMessage(), e);
            }
        }
        previous = current;
        current = fresh;
        version++;
        List<String> live = changed.stream().filter(this::isLive).toList();
        List<String> restart = changed.stream().filter(k -> !isLive(k)).toList();
        Map<String, String> hashes = new LinkedHashMap<>();
        // A hash of a short secret could be checked against guesses, so secrets get none.
        changed.forEach(k -> hashes.put(k, fresh.isSecret(k) ? "secret"
            : value(fresh, k).map(ConfigReloader::shortHash).orElse("unset")));
        Change change = new Change(version, Instant.now(), true, changed, live, restart, hashes, null, trigger);
        remember(change);
        LOG.log(System.Logger.Level.INFO, "Config v" + version + " (" + trigger + "): " + changed.size() + " key"
            + (changed.size() == 1 ? "" : "s") + " changed" + (live.isEmpty() ? "" : "; live now: " + String.join(", ", live)));
        for (String key : restart) {
            LOG.log(System.Logger.Level.WARNING, key + " changed; " + readBy(key) + " reads it at startup, so restart to apply it.");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("trigger", trigger);
        details.put("changed", String.join(",", changed));
        details.put("hashes", hashes.toString());
        if (!restart.isEmpty()) {
            details.put("restartRequired", String.join(",", restart));
        }
        Audit.success("config.change", "v" + version, details);
        return change;
    }

    private static <T> void queue(ConfigRecords.Bound<T> bound, Config fresh, LiveChanges changes) {
        T next = bound.reader().read(fresh);
        bound.reader().update(bound.value(), next, changes);
    }

    private Change rejected(String error, String trigger) {
        Change change = new Change(version, Instant.now(), false, List.of(), List.of(), restartRequired(), Map.of(), error, trigger);
        remember(change);
        LOG.log(System.Logger.Level.ERROR, "Config reload (" + trigger + ") rejected; nothing changed and v" + version
            + " stays in effect:\n" + error);
        Audit.failure("config.change", "v" + version, Map.of("trigger", trigger, "error", error));
        return change;
    }

    private void remember(Change change) {
        history.addFirst(change);
        while (history.size() > KEEP) {
            history.removeLast();
        }
    }

    /** Changed keys, with list items reported as their list: {@code users.domains}, not {@code users.domains[1]}. */
    private static List<String> changedKeys(Config before, Config after) {
        TreeSet<String> keys = new TreeSet<>();
        before.keys().forEach(k -> keys.add(listKey(k)));
        after.keys().forEach(k -> keys.add(listKey(k)));
        return keys.stream().filter(k -> !Objects.equals(value(before, k), value(after, k))).toList();
    }

    private static String listKey(String key) {
        return key.replaceFirst("\\[\\d+]$", "");
    }

    private static Optional<String> value(Config config, String key) {
        Optional<String> single = config.lookup(key);
        if (single.isPresent()) {
            return single;
        }
        List<String> items = config.getList(key);
        return items.isEmpty() ? Optional.empty() : Optional.of(String.join(",", items));
    }

    private List<ConfigKey> recordKeys() {
        return container.find(ConfigRecords.class).map(ConfigRecords::all).orElse(List.of()).stream()
            .flatMap(b -> b.reader().keys().stream()).toList();
    }

    /** Whether a change to the key takes effect without a restart: a Live component or a watcher reads it. */
    private boolean isLive(String key) {
        return startup.watched(key) || recordKeys().stream().anyMatch(k -> k.live() && k.covers(key));
    }

    private String readBy(String key) {
        return container.find(ConfigRecords.class).map(ConfigRecords::all).orElse(List.of()).stream()
            .filter(b -> b.reader().keys().stream().anyMatch(k -> k.covers(key)))
            .map(b -> b.reader().type().getSimpleName()).findFirst().orElse("the app");
    }

    private static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ state

    /**
     * The config in effect now: the startup config, or the last reload that applied.
     *
     * @return the config
     */
    public synchronized Config current() {
        return current;
    }

    /**
     * The config version: 1 at startup, one more for each reload that changed something.
     *
     * @return the version
     */
    public synchronized int version() {
        return version;
    }

    /**
     * Recent reloads, newest first, including rejected ones; up to 20.
     *
     * @return the reloads
     */
    public synchronized List<Change> history() {
        return List.copyOf(history);
    }

    /**
     * Keys whose value differs from startup but that no {@code Live} component reads, so the app
     * still uses the startup value until it restarts.
     *
     * @return the keys, sorted
     */
    public synchronized List<String> restartRequired() {
        return changedKeys(startup, current).stream().filter(k -> !isLive(k)).toList();
    }

    // ------------------------------------------------------------------ health and broadcast

    @Override
    public String name() {
        return "config";
    }

    /**
     * Up, with the version and any keys that wait for a restart. {@code /health} lists it once a
     * reload has changed something.
     */
    @Override
    public Health check() {
        Health health = Health.up().with("version", version());
        List<String> restart = restartRequired();
        return restart.isEmpty() ? health : health.with("restartRequired", restart);
    }

    @Override
    public void connect(Broadcast broadcast) {
        this.broadcast = broadcast;
        broadcast.subscribe(CHANNEL, message -> reload("a reload asked for on another instance"));
    }

    // ------------------------------------------------------------------ watching folders

    /**
     * Watches {@code ./config}, the secret folders and {@code marlin.config.watch}, unless
     * {@code marlin.config.reload.watch} is false.
     */
    @Override
    public void onStart() throws IOException {
        startup.secretsPoll().ifPresent(every -> pollThread = Thread.ofVirtual().name("marlin-config-poll").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(every);
                    reload("a poll of the secret stores");
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "Polling the secret stores failed; trying again in " + every + ": "
                        + e.getMessage(), e);
                }
            }
        }));
        if (!startup.getBoolean("marlin.config.reload.watch", true)) {
            return;
        }
        List<Path> folders = new ArrayList<>();
        Path config = startup.workingDir().resolve("config");
        if (Files.isDirectory(config)) {
            folders.add(config);
        }
        for (Path secrets : startup.secretDirs()) {
            if (!folders.contains(secrets)) {
                folders.add(secrets);
            }
        }
        for (String folder : startup.getList("marlin.config.watch")) {
            Path path = startup.workingDir().resolve(folder);
            if (!Files.isDirectory(path)) {
                throw new ConfigException("marlin.config.watch lists " + folder + ", which isn't a folder. Fix the path, or remove it"
                    + " from the list.");
            }
            folders.add(path);
        }
        if (folders.isEmpty()) {
            return;
        }
        WatchService service = FileSystems.getDefault().newWatchService();
        for (Path folder : folders) {
            folder.register(service, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_DELETE);
        }
        watcher = service;
        Duration settle = startup.getDuration("marlin.config.reload.settle", Duration.ofMillis(500));
        watchThread = Thread.ofVirtual().name("marlin-config-watch").start(() -> watch(service, settle));
        LOG.log(System.Logger.Level.DEBUG, "Watching " + folders + " for config changes");
    }

    private void watch(WatchService service, Duration settle) {
        try {
            while (true) {
                WatchKey key = service.take();
                Optional<Path> changed = key.pollEvents().stream().map(e -> e.context()).filter(Path.class::isInstance)
                    .map(Path.class::cast).findFirst();
                key.reset();
                // Editors and Kubernetes write in several steps: wait until the events stop.
                WatchKey more;
                while ((more = service.poll(settle.toMillis(), TimeUnit.MILLISECONDS)) != null) {
                    more.pollEvents();
                    more.reset();
                }
                reload("a change to " + changed.map(Path::toString).orElse("a watched folder"));
            }
        } catch (InterruptedException | ClosedWatchServiceException e) {
            // Stopping.
        }
    }

    @Override
    public void onStop() throws IOException {
        WatchService service = watcher;
        if (service != null) {
            service.close();
        }
        if (watchThread != null) {
            watchThread.interrupt();
        }
        if (pollThread != null) {
            pollThread.interrupt();
        }
    }
}
