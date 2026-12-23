package dev.blackmarlin.network;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The addresses Tor traffic leaves from, from the Tor Project's public exit list (ADR 0059). The
 * list is downloaded when the app starts listening and again every {@code refresh-every} (a day).
 * A failed download keeps the last list and tries again within the hour; until the first one
 * succeeds, {@link #loaded()} is false and lookups say unknown, never "not Tor".
 */
public final class TorExits {

    /** The Tor Project's list: one address per line. */
    public static final URI LIST = URI.create("https://check.torproject.org/torbulkexitlist");

    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Duration RETRY = Duration.ofHours(1);
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.network");

    private final URI source;
    private final Duration every;
    private final HttpClient http;
    private volatile Set<String> exits;
    private Thread refresher;
    private volatile boolean stopped;

    private TorExits(URI source, Duration every, Set<String> exits) {
        this.source = source;
        this.every = every;
        this.exits = exits;
        this.http = source == null ? null
            : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    /**
     * A list downloaded from {@code source} every {@code every}, once {@link #start()} is called.
     *
     * @param source such as {@link #LIST}
     * @param every  how often to download it again
     * @return the list, not loaded yet
     */
    public static TorExits from(URI source, Duration every) {
        if (every.compareTo(Duration.ofMinutes(10)) < 0) {
            throw new IllegalArgumentException("marlin.network.tor.refresh-every is " + every + "; the list changes over hours,"
                + " so use PT10M or longer (the default is P1D).");
        }
        return new TorExits(source, every, null);
    }

    /** A fixed list, such as in tests; never downloaded. */
    public static TorExits of(Collection<String> addresses) {
        return new TorExits(null, null, parse(String.join("\n", addresses)));
    }

    /** Whether a list has been loaded. */
    public boolean loaded() {
        return exits != null;
    }

    /** How many addresses the list holds; 0 before it's loaded. */
    public int size() {
        Set<String> known = exits;
        return known == null ? 0 : known.size();
    }

    /**
     * Whether an address is a Tor exit.
     *
     * @param ip the caller's address
     * @return empty until the list is loaded
     */
    public Optional<Boolean> contains(String ip) {
        Set<String> known = exits;
        if (known == null) {
            return Optional.empty();
        }
        String normal = normalize(ip);
        return Optional.of(normal != null && known.contains(normal));
    }

    /** Starts downloading in the background; marlin-network calls it once the app listens. A fixed list does nothing. */
    public synchronized void start() {
        if (source == null || refresher != null || stopped) {
            return;
        }
        refresher = Thread.ofVirtual().name("marlin-tor-exits").start(this::loop);
    }

    /** Stops the downloads; marlin-network calls it when the app shuts down. */
    public synchronized void stop() {
        stopped = true;
        if (refresher != null) {
            refresher.interrupt();
        }
    }

    private void loop() {
        boolean warned = false;
        while (!stopped) {
            Duration wait = every;
            try {
                refresh();
                warned = false;
            } catch (IOException | RuntimeException e) {
                wait = every.compareTo(RETRY) < 0 ? every : RETRY;
                if (!warned) {
                    LOG.log(System.Logger.Level.WARNING, "The Tor exit list wasn't downloaded from " + source + " (" + e.getMessage()
                        + "); " + (loaded() ? "the last list is kept" : "Tor stays unknown") + " and it's tried again in " + wait
                        + ". Set marlin.network.tor.enabled: false where the server can't reach it.");
                    warned = true;
                }
            } catch (InterruptedException e) {
                return;
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Downloads the list once; the background loop calls it. */
    void refresh() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(source).timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("status " + response.statusCode());
            }
            byte[] bytes = body.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new IOException("the list is over 8 MB, so it isn't the exit list");
            }
            Set<String> parsed = parse(new String(bytes, StandardCharsets.UTF_8));
            if (parsed.isEmpty()) {
                throw new IOException("the list has no addresses");
            }
            exits = parsed;
        }
    }

    static Set<String> parse(String text) {
        Set<String> found = new HashSet<>();
        for (String line : text.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String normal = normalize(trimmed);
            if (normal != null) {
                found.add(normal);
            }
        }
        return Set.copyOf(found);
    }

    /** One spelling per address, so {@code ::1} and {@code 0:0:0:0:0:0:0:1} match; null for anything that isn't one. */
    static String normalize(String ip) {
        if (ip == null || ip.isEmpty() || ip.length() > 45) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(ip).getHostAddress();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
